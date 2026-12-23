package dev.secondpass.sourcefix;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.secondpass.doc.InvoiceDoc;
import dev.secondpass.rules.Validator;
import dev.secondpass.sourcefix.BatchAnswer.Cause;
import dev.secondpass.tenant.Connector;
import dev.secondpass.tenant.Connector.MapEntry;
import dev.secondpass.tenant.Evidence;
import dev.secondpass.tenant.Tenant;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * A synthetic tenant and invoice builder for the tests and the experiment. Everything is made up here:
 * the records, the field map and the invoice template. Faults are planted in the field map or in the
 * records, and the batch is whatever the official rules reject.
 */
final class Fixture {
    static final ObjectMapper JSON = new ObjectMapper();
    static final String PACK = "pint-ae", VERSION = "1.0.5";
    private static final DateTimeFormatter SOURCE_DATE = DateTimeFormatter.ofPattern("dd/MM/uuuu");
    private static final List<String> EMIRATES = List.of("DXB", "AUH", "SHJ", "AJM", "RAK", "FUJ", "UAQ");

    private static Validator validator;

    /** True when the official rule files can be found under SECONDPASS_HOME. */
    static boolean available() {
        Path home = Validator.defaultHome();
        return Files.exists(home.resolve("rulepacks.json")) && Files.isDirectory(home.resolve("vendor/pint-ae/" + VERSION));
    }

    static synchronized Validator validator() {
        if (validator == null) {
            try {
                validator = new Validator(Validator.defaultHome());
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        return validator;
    }

    enum Fault {
        /** IssueDate read month-first; history made by the previous, correct pattern. */
        DATE_SWAP_OLD_HISTORY,
        /** IssueDate read month-first; history made by the same broken pattern (only days up to 12 got through). */
        DATE_SWAP_SAME_HISTORY,
        /** Buyer tax number filled from the trade licence number. */
        LICENCE_IN_TRN,
        /** Buyer tax number no longer trimmed; some customers have it stored with spaces. */
        MISSING_TRIM,
        /** The country lookup table lacks one country. */
        LOOKUP_MISSING,
        /** One customer's tax number has 14 digits. Nothing in the data says what it should be. */
        BAD_RECORD_UNFIXABLE,
        /** One customer's tax number is stored with dashes. */
        BAD_RECORD_SEPARATORS,
        /** The date fault and the lookup fault together, plus a few invoices edited after export. */
        MIXED,
        /** Buyer tax number filled from the licence; two other fields both hold valid tax numbers and history cannot tell them apart. */
        AMBIGUOUS
    }

    /** One planted cause: what the answer should name, for which cases, and what it should (or should not) patch. */
    record Planted(Cause cause, Set<String> caseIds, MapEntry patch, BatchAnswer.RecordPatch recordPatch, boolean refusal) {}

    record Scenario(Fault fault, Path tenantDir, Path batchDir, Connector current, Connector previous,
                    List<Planted> planted, Set<String> wrongHistory, Map<String, InvoiceDoc> history) {}

    // ---- the correct field map ----

    static final String TRN = "/Invoice/cac:AccountingCustomerParty/cac:Party/cac:PartyTaxScheme/cbc:CompanyID";
    static final String COUNTRY = "/Invoice/cac:AccountingCustomerParty/cac:Party/cac:PostalAddress/cac:Country/cbc:IdentificationCode";
    static final String ISSUE = "/Invoice/cbc:IssueDate";

    static List<MapEntry> correctMap() {
        String sup = "/Invoice/cac:AccountingSupplierParty/cac:Party";
        String cus = "/Invoice/cac:AccountingCustomerParty/cac:Party";
        String line = "/Invoice/cac:InvoiceLine[*]";
        List<MapEntry> m = new ArrayList<>();
        m.add(new MapEntry("/Invoice/cbc:ID", "sales_doc.doc_no", "identity"));
        m.add(new MapEntry("/Invoice/cbc:UUID", "sales_doc.uuid", "identity"));
        m.add(new MapEntry(ISSUE, "sales_doc.doc_date", "date:dd/MM/yyyy"));
        m.add(new MapEntry("/Invoice/cbc:DueDate", "sales_doc.due_date", "date:dd/MM/yyyy"));
        m.add(new MapEntry(sup + "/cbc:EndpointID", "entity.endpoint", "identity"));
        m.add(new MapEntry(sup + "/cac:PostalAddress/cbc:StreetName", "entity.street", "trim"));
        m.add(new MapEntry(sup + "/cac:PostalAddress/cbc:CityName", "entity.city", "trim"));
        m.add(new MapEntry(sup + "/cac:PostalAddress/cbc:CountrySubentity", "entity.emirate", "upper"));
        m.add(new MapEntry(sup + "/cac:PartyTaxScheme/cbc:CompanyID", "entity.trn", "trim"));
        m.add(new MapEntry(sup + "/cac:PartyLegalEntity/cbc:RegistrationName", "entity.name", "trim"));
        m.add(new MapEntry(sup + "/cac:PartyLegalEntity/cbc:CompanyID", "entity.licence_no", "trim"));
        m.add(new MapEntry(cus + "/cbc:EndpointID", "client.endpoint", "identity"));
        m.add(new MapEntry(cus + "/cac:PostalAddress/cbc:StreetName", "client.street", "trim"));
        m.add(new MapEntry(cus + "/cac:PostalAddress/cbc:CityName", "client.city", "trim"));
        m.add(new MapEntry(cus + "/cac:PostalAddress/cbc:CountrySubentity", "client.emirate", "upper"));
        m.add(new MapEntry(COUNTRY, "client.country", "lookup:country"));
        m.add(new MapEntry(TRN, "client.trn", "trim"));
        m.add(new MapEntry(cus + "/cac:PartyLegalEntity/cbc:RegistrationName", "client.name", "trim"));
        m.add(new MapEntry(cus + "/cac:PartyLegalEntity/cbc:CompanyID", "client.licence_no", "trim"));
        m.add(new MapEntry("/Invoice/cac:TaxTotal/cbc:TaxAmount", "sales_doc.total_tax", "decimal:2"));
        m.add(new MapEntry("/Invoice/cac:TaxTotal/cac:TaxSubtotal/cbc:TaxableAmount", "sales_doc.total_net", "decimal:2"));
        m.add(new MapEntry("/Invoice/cac:TaxTotal/cac:TaxSubtotal/cbc:TaxAmount", "sales_doc.total_tax", "decimal:2"));
        m.add(new MapEntry("/Invoice/cac:LegalMonetaryTotal/cbc:LineExtensionAmount", "sales_doc.total_net", "decimal:2"));
        m.add(new MapEntry("/Invoice/cac:LegalMonetaryTotal/cbc:TaxExclusiveAmount", "sales_doc.total_net", "decimal:2"));
        m.add(new MapEntry("/Invoice/cac:LegalMonetaryTotal/cbc:TaxInclusiveAmount", "sales_doc.total_gross", "decimal:2"));
        m.add(new MapEntry("/Invoice/cac:LegalMonetaryTotal/cbc:PayableAmount", "sales_doc.total_gross", "decimal:2"));
        m.add(new MapEntry(line + "/cbc:ID", "sales_doc.lines[*].no", "identity"));
        m.add(new MapEntry(line + "/cbc:InvoicedQuantity", "sales_doc.lines[*].qty", "decimal:2"));
        m.add(new MapEntry(line + "/cbc:LineExtensionAmount", "sales_doc.lines[*].net", "decimal:2"));
        m.add(new MapEntry(line + "/cac:Item/cbc:Name", "sales_doc.lines[*].item", "trim"));
        m.add(new MapEntry(line + "/cac:Price/cbc:PriceAmount", "sales_doc.lines[*].price", "decimal:2"));
        m.add(new MapEntry(line + "/cac:Price/cac:AllowanceCharge/cbc:BaseAmount", "sales_doc.lines[*].price", "decimal:2"));
        m.add(new MapEntry(line + "/cac:ItemPriceExtension/cbc:Amount", "sales_doc.lines[*].gross", "decimal:2"));
        m.add(new MapEntry(line + "/cac:ItemPriceExtension/cac:TaxTotal/cbc:TaxAmount", "sales_doc.lines[*].tax", "decimal:2"));
        return m;
    }

    static List<MapEntry> replace(List<MapEntry> map, MapEntry e) {
        List<MapEntry> out = new ArrayList<>();
        for (MapEntry m : map) out.add(m.path().equals(e.path()) ? e : m);
        return out;
    }

    static Map<String, Map<String, String>> lookups(boolean withOman) {
        Map<String, String> country = new LinkedHashMap<>();
        country.put("United Arab Emirates", "AE");
        country.put("Saudi Arabia", "SA");
        if (withOman) country.put("Oman", "OM");
        country.put("Bahrain", "BH");
        return Map.of("country", country);
    }

    static Connector connector(List<MapEntry> map, Map<String, Map<String, String>> lookups) {
        return new Connector("synthetic", Map.of(
                "sales_doc", new Connector.RecordType("doc_no", "erp", Map.of("customer", "client", "seller", "entity")),
                "client", new Connector.RecordType("client_no", "crm", Map.of()),
                "entity", new Connector.RecordType("entity_no", "erp", Map.of())),
                Map.of(), List.of("erp", "crm"), new Connector.InvoiceKey("/Invoice/cbc:ID", "sales_doc", "doc_no"), lookups, map);
    }

    // ---- records ----

    private static String digits(Random rng, int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) sb.append((char) ('0' + rng.nextInt(10)));
        return sb.toString();
    }

    static String trn(Random rng) {
        return "1" + digits(rng, 11) + "003";
    }

    static ObjectNode entity(Random rng) {
        String trn = trn(rng);
        ObjectNode e = JSON.createObjectNode();
        e.put("entity_no", "E1");
        e.put("name", "Sample Seller Trading LLC");
        e.put("trn", trn);
        e.put("endpoint", trn.substring(0, 10));
        e.put("licence_no", "TL-" + digits(rng, 6));
        e.put("street", "Warehouse Road " + (1 + rng.nextInt(90)));
        e.put("city", "Dubai");
        e.put("emirate", "dxb");
        e.put("country", "United Arab Emirates");
        return e;
    }

    static ObjectNode client(Random rng, int n, String country) {
        String trn = trn(rng);
        ObjectNode c = JSON.createObjectNode();
        c.put("client_no", String.format("C%03d", n));
        c.put("name", "Sample Customer " + n + " FZE");
        c.put("trn", trn);
        c.put("endpoint", trn.substring(0, 10));
        c.put("licence_no", "CN-" + digits(rng, 7));
        c.put("street", "Block " + (1 + rng.nextInt(40)) + " Street " + (1 + rng.nextInt(30)));
        boolean uae = country.equals("United Arab Emirates");
        c.put("city", uae ? "City " + (1 + rng.nextInt(9)) : "Muscat");
        c.put("emirate", uae ? EMIRATES.get(rng.nextInt(EMIRATES.size())) : "Muscat");
        c.put("country", country);
        return c;
    }

    static ObjectNode salesDoc(Random rng, int n, String client, LocalDate date) {
        ObjectNode d = JSON.createObjectNode();
        String no = String.format("INV-%06d", n);
        d.put("doc_no", no);
        d.put("uuid", new UUID(rng.nextLong() & 0xffffffffffff0fffL | 0x4000L, rng.nextLong() & 0x3fffffffffffffffL | 0x8000000000000000L).toString());
        d.put("doc_date", date.format(SOURCE_DATE));
        d.put("due_date", date.plusDays(30).format(SOURCE_DATE));
        d.put("customer", client);
        d.put("seller", "E1");
        ArrayNode lines = d.putArray("lines");
        BigDecimal net = BigDecimal.ZERO, tax = BigDecimal.ZERO;
        int count = 1 + rng.nextInt(2);
        for (int i = 1; i <= count; i++) {
            int qty = 1 + rng.nextInt(20);
            int price = 10 * (1 + rng.nextInt(50));
            BigDecimal lineNet = BigDecimal.valueOf((long) qty * price);
            BigDecimal lineTax = lineNet.multiply(new BigDecimal("0.05")).setScale(2);
            ObjectNode l = lines.addObject();
            l.put("no", String.valueOf(i));
            l.put("item", "Item " + (100 + rng.nextInt(900)));
            l.put("qty", String.valueOf(qty));
            l.put("price", String.valueOf(price));
            l.put("net", lineNet.toPlainString());
            l.put("tax", lineTax.toPlainString());
            l.put("gross", lineNet.add(lineTax).toPlainString());
            net = net.add(lineNet);
            tax = tax.add(lineTax);
        }
        d.put("total_net", net.toPlainString());
        d.put("total_tax", tax.toPlainString());
        d.put("total_gross", net.add(tax).toPlainString());
        return d;
    }

    // ---- the invoice template (written for this fixture) ----

    private static final String TEMPLATE = """
            <?xml version="1.0" encoding="UTF-8"?>
            <Invoice xmlns="urn:oasis:names:specification:ubl:schema:xsd:Invoice-2"
                     xmlns:cac="urn:oasis:names:specification:ubl:schema:xsd:CommonAggregateComponents-2"
                     xmlns:cbc="urn:oasis:names:specification:ubl:schema:xsd:CommonBasicComponents-2">
              <cbc:CustomizationID>urn:peppol:pint:billing-1@ae-1</cbc:CustomizationID>
              <cbc:ProfileID>urn:peppol:bis:billing</cbc:ProfileID>
              <cbc:ProfileExecutionID>00000000</cbc:ProfileExecutionID>
              <cbc:ID>-</cbc:ID>
              <cbc:UUID>-</cbc:UUID>
              <cbc:IssueDate>2000-01-01</cbc:IssueDate>
              <cbc:DueDate>2000-01-01</cbc:DueDate>
              <cbc:InvoiceTypeCode>380</cbc:InvoiceTypeCode>
              <cbc:DocumentCurrencyCode>AED</cbc:DocumentCurrencyCode>
              <cac:AccountingSupplierParty>
                <cac:Party>
                  <cbc:EndpointID schemeID="0235">-</cbc:EndpointID>
                  <cac:PostalAddress>
                    <cbc:StreetName>-</cbc:StreetName>
                    <cbc:CityName>-</cbc:CityName>
                    <cbc:CountrySubentity>-</cbc:CountrySubentity>
                    <cac:Country><cbc:IdentificationCode>AE</cbc:IdentificationCode></cac:Country>
                  </cac:PostalAddress>
                  <cac:PartyTaxScheme>
                    <cbc:CompanyID>-</cbc:CompanyID>
                    <cac:TaxScheme><cbc:ID>VAT</cbc:ID></cac:TaxScheme>
                  </cac:PartyTaxScheme>
                  <cac:PartyLegalEntity>
                    <cbc:RegistrationName>-</cbc:RegistrationName>
                    <cbc:CompanyID schemeAgencyID="TL" schemeAgencyName="Licensing authority">-</cbc:CompanyID>
                  </cac:PartyLegalEntity>
                </cac:Party>
              </cac:AccountingSupplierParty>
              <cac:AccountingCustomerParty>
                <cac:Party>
                  <cbc:EndpointID schemeID="0235">-</cbc:EndpointID>
                  <cac:PostalAddress>
                    <cbc:StreetName>-</cbc:StreetName>
                    <cbc:CityName>-</cbc:CityName>
                    <cbc:CountrySubentity>-</cbc:CountrySubentity>
                    <cac:Country><cbc:IdentificationCode>-</cbc:IdentificationCode></cac:Country>
                  </cac:PostalAddress>
                  <cac:PartyTaxScheme>
                    <cbc:CompanyID>-</cbc:CompanyID>
                    <cac:TaxScheme><cbc:ID>VAT</cbc:ID></cac:TaxScheme>
                  </cac:PartyTaxScheme>
                  <cac:PartyLegalEntity>
                    <cbc:RegistrationName>-</cbc:RegistrationName>
                    <cbc:CompanyID schemeAgencyID="TL" schemeAgencyName="Licensing authority">-</cbc:CompanyID>
                  </cac:PartyLegalEntity>
                </cac:Party>
              </cac:AccountingCustomerParty>
              <cac:PaymentMeans>
                <cbc:PaymentMeansCode name="Debit Card">55</cbc:PaymentMeansCode>
                <cac:CardAccount>
                  <cbc:PrimaryAccountNumberID>XXXXXXXXXXXX0000</cbc:PrimaryAccountNumberID>
                  <cbc:NetworkID>CARD</cbc:NetworkID>
                  <cbc:HolderName>Card Holder</cbc:HolderName>
                </cac:CardAccount>
              </cac:PaymentMeans>
              <cac:TaxTotal>
                <cbc:TaxAmount currencyID="AED">0</cbc:TaxAmount>
                <cbc:TaxIncludedIndicator>false</cbc:TaxIncludedIndicator>
                <cac:TaxSubtotal>
                  <cbc:TaxableAmount currencyID="AED">0</cbc:TaxableAmount>
                  <cbc:TaxAmount currencyID="AED">0</cbc:TaxAmount>
                  <cac:TaxCategory>
                    <cbc:ID>S</cbc:ID>
                    <cbc:Percent>5</cbc:Percent>
                    <cac:TaxScheme><cbc:ID>VAT</cbc:ID></cac:TaxScheme>
                  </cac:TaxCategory>
                </cac:TaxSubtotal>
              </cac:TaxTotal>
              <cac:LegalMonetaryTotal>
                <cbc:LineExtensionAmount currencyID="AED">0</cbc:LineExtensionAmount>
                <cbc:TaxExclusiveAmount currencyID="AED">0</cbc:TaxExclusiveAmount>
                <cbc:TaxInclusiveAmount currencyID="AED">0</cbc:TaxInclusiveAmount>
                <cbc:PayableAmount currencyID="AED">0</cbc:PayableAmount>
              </cac:LegalMonetaryTotal>
              <cac:InvoiceLine>
                <cbc:ID>-</cbc:ID>
                <cbc:InvoicedQuantity unitCode="H87">0</cbc:InvoicedQuantity>
                <cbc:LineExtensionAmount currencyID="AED">0</cbc:LineExtensionAmount>
                <cac:Item>
                  <cbc:Description>Goods</cbc:Description>
                  <cbc:Name>-</cbc:Name>
                  <cac:CommodityClassification>
                    <cbc:CommodityCode>G</cbc:CommodityCode>
                    <cbc:ItemClassificationCode listID="HS">0000</cbc:ItemClassificationCode>
                  </cac:CommodityClassification>
                  <cac:ClassifiedTaxCategory>
                    <cbc:ID>S</cbc:ID>
                    <cbc:Percent>5</cbc:Percent>
                    <cac:TaxScheme><cbc:ID>VAT</cbc:ID></cac:TaxScheme>
                  </cac:ClassifiedTaxCategory>
                </cac:Item>
                <cac:Price>
                  <cbc:PriceAmount currencyID="AED">0</cbc:PriceAmount>
                  <cbc:BaseQuantity unitCode="H87">1</cbc:BaseQuantity>
                  <cac:AllowanceCharge>
                    <cbc:ChargeIndicator>false</cbc:ChargeIndicator>
                    <cbc:Amount currencyID="AED">0</cbc:Amount>
                    <cbc:BaseAmount currencyID="AED">0</cbc:BaseAmount>
                  </cac:AllowanceCharge>
                </cac:Price>
                <cac:ItemPriceExtension>
                  <cbc:Amount currencyID="AED">0</cbc:Amount>
                  <cac:TaxTotal><cbc:TaxAmount currencyID="AED">0</cbc:TaxAmount></cac:TaxTotal>
                </cac:ItemPriceExtension>
              </cac:InvoiceLine>
            </Invoice>
            """;

    /**
     * Exports one sales document the way the tenant's system would with the given field map. When a transform
     * fails the export writes the raw source text (an assumption: the contract does not say what an export does then).
     */
    static InvoiceDoc render(Tenant tenant, ObjectNode doc, InvoiceDoc.ChildOrder order) {
        InvoiceDoc inv = InvoiceDoc.parse(TEMPLATE.strip().getBytes(StandardCharsets.UTF_8));
        for (int i = 1; i < doc.get("lines").size(); i++) inv.duplicate("/Invoice/cac:InvoiceLine[1]");
        inv.set("/Invoice/cbc:ID[1]", doc.get("doc_no").asText());
        Evidence ev = Evidence.link(tenant, inv);
        for (Evidence.Mapped m : ev.mapped(inv.docType())) {
            String v = m.error() == null ? m.value() : m.raw();
            if (v == null) continue;
            if (inv.exists(m.path())) inv.set(m.path(), v);
            else inv.add(m.path(), v, order);
        }
        return InvoiceDoc.parse(inv.toXml());
    }

    // ---- writing a tenant and a batch ----

    static Path writeTenant(Path dir, Connector c, List<ObjectNode> docs, List<ObjectNode> clients, ObjectNode entity) {
        try {
            Files.createDirectories(dir.resolve("records"));
            JSON.writerWithDefaultPrettyPrinter().writeValue(dir.resolve("connector.json").toFile(), c);
            writeLines(dir.resolve("records/sales_doc.jsonl"), docs);
            writeLines(dir.resolve("records/client.jsonl"), clients);
            writeLines(dir.resolve("records/entity.jsonl"), List.of(entity));
            return dir;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void writeLines(Path file, List<ObjectNode> rows) throws IOException {
        StringBuilder sb = new StringBuilder();
        for (ObjectNode r : rows) sb.append(JSON.writeValueAsString(r)).append('\n');
        Files.writeString(file, sb.toString());
    }

    /** Builds a scenario folder: tenant/ (current field map), previous/ (the map before the fault) and batch/. */
    static Scenario build(Path dir, Fault fault, long seed, int batchSize, int historySize) {
        Random rng = new Random(seed);
        ObjectNode entity = entity(rng);
        int clientCount = 40;
        List<ObjectNode> clients = new ArrayList<>();
        for (int i = 1; i <= clientCount; i++) clients.add(client(rng, i, "United Arab Emirates"));

        List<MapEntry> good = correctMap();
        List<MapEntry> broken = good;
        boolean omanKnownBefore = true, omanKnownNow = true;
        boolean historyFromBrokenMap = false;
        Set<String> omanClients = new LinkedHashSet<>();
        Set<String> paddedClients = new LinkedHashSet<>();
        String badClient = null;
        String badTrnFix = null;
        Set<String> differentClients = new LinkedHashSet<>();

        switch (fault) {
            case DATE_SWAP_OLD_HISTORY -> broken = replace(good, new MapEntry(ISSUE, "sales_doc.doc_date", "date:MM/dd/yyyy"));
            case DATE_SWAP_SAME_HISTORY -> {
                broken = replace(good, new MapEntry(ISSUE, "sales_doc.doc_date", "date:MM/dd/yyyy"));
                historyFromBrokenMap = true;
            }
            case LICENCE_IN_TRN -> broken = replace(good, new MapEntry(TRN, "client.licence_no", "trim"));
            case MISSING_TRIM -> {
                broken = replace(good, new MapEntry(TRN, "client.trn", "identity"));
                for (int i = 0; i < clientCount; i += 3) {
                    ObjectNode c = clients.get(i);
                    c.put("trn", (i % 2 == 0 ? " " : "") + c.get("trn").asText() + "  ");
                    paddedClients.add(c.get("client_no").asText());
                }
            }
            case LOOKUP_MISSING, MIXED -> {
                omanKnownNow = false;
                for (int i = 4; i < clientCount; i += 9) {
                    ObjectNode c = client(rng, i + 1, "Oman");
                    clients.set(i, c);
                    omanClients.add(c.get("client_no").asText());
                }
                if (fault == Fault.MIXED) broken = replace(good, new MapEntry(ISSUE, "sales_doc.doc_date", "date:MM/dd/yyyy"));
            }
            case BAD_RECORD_UNFIXABLE, BAD_RECORD_SEPARATORS -> {
                ObjectNode c = clients.get(7);
                badClient = c.get("client_no").asText();
                String t = c.get("trn").asText();
                badTrnFix = t;
                c.put("trn", fault == Fault.BAD_RECORD_UNFIXABLE ? t.substring(0, 14)
                        : t.substring(0, 3) + "-" + t.substring(3, 7) + "-" + t.substring(7, 11) + "-" + t.substring(11));
            }
            case AMBIGUOUS -> {
                broken = replace(good, new MapEntry(TRN, "client.licence_no", "trim"));
                for (int i = 0; i < clientCount; i++) {
                    ObjectNode c = clients.get(i);
                    boolean differ = i % 2 == 1;
                    c.put("vat_group_trn", differ ? trn(rng) : c.get("trn").asText());
                    if (differ) differentClients.add(c.get("client_no").asText());
                }
            }
        }
        Connector current = connector(broken, lookups(omanKnownNow));
        Connector previous = connector(good, lookups(omanKnownBefore));

        // Sales documents: the batch and the history are drawn from the same customers.
        List<ObjectNode> docs = new ArrayList<>();
        int[] next = {1};
        Predicate<ObjectNode> anyClient = c -> true;
        List<ObjectNode> batchDocs = new ArrayList<>();
        List<ObjectNode> historyDocs = new ArrayList<>();
        int unrelated = fault == Fault.MIXED ? Math.max(2, batchSize / 25) : 0;
        int faulty = batchSize - unrelated;
        final String bad = badClient;
        for (int i = 0; i < faulty; i++) {
            ObjectNode c;
            LocalDate date;
            switch (fault) {
                case DATE_SWAP_OLD_HISTORY, DATE_SWAP_SAME_HISTORY -> { c = pick(rng, clients, anyClient); date = date(rng, 13, 28); }
                case MISSING_TRIM -> { c = pick(rng, clients, x -> paddedClients.contains(x.get("client_no").asText())); date = date(rng, 1, 28); }
                case LOOKUP_MISSING -> { c = pick(rng, clients, x -> omanClients.contains(x.get("client_no").asText())); date = date(rng, 1, 28); }
                case MIXED -> {
                    if (i % 3 == 0) { c = pick(rng, clients, x -> omanClients.contains(x.get("client_no").asText())); date = date(rng, 1, 12); }
                    else { c = pick(rng, clients, x -> !omanClients.contains(x.get("client_no").asText())); date = date(rng, 13, 28); }
                }
                case BAD_RECORD_UNFIXABLE, BAD_RECORD_SEPARATORS -> { c = pick(rng, clients, x -> x.get("client_no").asText().equals(bad)); date = date(rng, 1, 28); }
                default -> { c = pick(rng, clients, anyClient); date = date(rng, 1, 28); }
            }
            batchDocs.add(salesDoc(rng, next[0]++, c.get("client_no").asText(), date));
        }
        List<ObjectNode> edited = new ArrayList<>();
        for (int i = 0; i < unrelated; i++) {
            ObjectNode d = salesDoc(rng, next[0]++, pick(rng, clients, x -> !omanClients.contains(x.get("client_no").asText())).get("client_no").asText(), date(rng, 1, 12));
            batchDocs.add(d);
            edited.add(d);
        }
        for (int i = 0; i < historySize; i++) {
            ObjectNode c;
            LocalDate date;
            switch (fault) {
                case DATE_SWAP_SAME_HISTORY -> { c = pick(rng, clients, anyClient); date = date(rng, 1, 12); }
                case LOOKUP_MISSING, MIXED -> { c = pick(rng, clients, x -> !omanClients.contains(x.get("client_no").asText())); date = date(rng, 1, 28); }
                case BAD_RECORD_UNFIXABLE, BAD_RECORD_SEPARATORS -> { c = pick(rng, clients, x -> !x.get("client_no").asText().equals(bad)); date = date(rng, 1, 28); }
                case AMBIGUOUS -> { c = pick(rng, clients, x -> !differentClients.contains(x.get("client_no").asText())); date = date(rng, 1, 28); }
                default -> { c = pick(rng, clients, anyClient); date = date(rng, 1, 28); }
            }
            historyDocs.add(salesDoc(rng, next[0]++, c.get("client_no").asText(), date));
        }
        docs.addAll(batchDocs);
        docs.addAll(historyDocs);

        Tenant now = tenant(writeTenant(dir.resolve("tenant"), current, docs, clients, entity));
        Tenant before = tenant(writeTenant(dir.resolve("previous"), previous, docs, clients, entity));
        Validator v = validator();
        InvoiceDoc.ChildOrder order = v.schema(v.pack(PACK, VERSION));

        Path batch = dir.resolve("batch");
        List<String> caseIds = new ArrayList<>();
        Map<String, InvoiceDoc> rendered = new LinkedHashMap<>();
        Set<String> editedIds = new LinkedHashSet<>();
        for (ObjectNode d : batchDocs) {
            InvoiceDoc inv = render(now, d, order);
            if (edited.contains(d)) {
                editedIds.add(d.get("doc_no").asText());
                if (editedIds.size() % 2 == 1) inv.set("/Invoice/cac:LegalMonetaryTotal[1]/cbc:PayableAmount[1]",
                        new BigDecimal(d.get("total_gross").asText()).add(BigDecimal.TEN).toPlainString());
                else inv.set("/Invoice/cbc:InvoiceTypeCode[1]", "999");
            }
            rendered.put(d.get("doc_no").asText(), inv);
        }
        List<String> ids = new ArrayList<>(rendered.keySet());
        List<Boolean> passes = ids.parallelStream().map(id -> v.validate(PACK, VERSION, rendered.get(id)).passes()).toList();
        for (int i = 0; i < ids.size(); i++) {
            if (passes.get(i)) continue;
            caseIds.add(ids.get(i));
            write(batch.resolve("cases").resolve(ids.get(i)).resolve("invoice.xml"), rendered.get(ids.get(i)).toXml());
            write(batch.resolve("cases").resolve(ids.get(i)).resolve("case.json"),
                    ("{\"case_id\":\"" + ids.get(i) + "\",\"tenant\":\"synthetic\",\"pack\":\"" + PACK + "\",\"version\":\"" + VERSION + "\"}").getBytes(StandardCharsets.UTF_8));
        }
        Map<String, InvoiceDoc> history = new LinkedHashMap<>();
        Map<String, InvoiceDoc> historyRendered = new LinkedHashMap<>();
        for (ObjectNode d : historyDocs) historyRendered.put(d.get("doc_no").asText(), render(historyFromBrokenMap ? now : before, d, order));
        List<String> hIds = new ArrayList<>(historyRendered.keySet());
        List<Boolean> hPass = hIds.parallelStream().map(id -> v.validate(PACK, VERSION, historyRendered.get(id)).passes()).toList();
        Set<String> wrongHistory = new LinkedHashSet<>();
        for (int i = 0; i < hIds.size(); i++) {
            if (!hPass.get(i)) continue;
            String id = hIds.get(i);
            history.put(id, historyRendered.get(id));
            write(batch.resolve("history").resolve(id + ".xml"), historyRendered.get(id).toXml());
            if (fault == Fault.DATE_SWAP_SAME_HISTORY) {
                ObjectNode d = historyDocs.get(i);
                LocalDate real = LocalDate.parse(d.get("doc_date").asText(), SOURCE_DATE);
                if (real.getDayOfMonth() != real.getMonthValue()) wrongHistory.add(id);
            }
        }
        ObjectNode b = JSON.createObjectNode();
        b.put("batch_id", fault.name().toLowerCase() + "-" + seed + "-" + batchSize);
        b.put("tenant", "synthetic");
        b.put("pack", PACK);
        b.put("version", VERSION);
        ArrayNode caseArray = b.putArray("case_ids");
        caseIds.forEach(caseArray::add);
        ArrayNode historyArray = b.putArray("history");
        history.keySet().forEach(historyArray::add);
        try {
            write(batch.resolve("batch.json"), JSON.writerWithDefaultPrettyPrinter().writeValueAsBytes(b));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }

        // What the answer should say.
        Set<String> cases = new LinkedHashSet<>(caseIds);
        Set<String> faultyCases = new LinkedHashSet<>(cases);
        faultyCases.removeAll(editedIds);
        List<Planted> planted = new ArrayList<>();
        Cause issue = new Cause("mapping", ISSUE);
        switch (fault) {
            case DATE_SWAP_OLD_HISTORY -> planted.add(new Planted(issue, cases, entry(good, ISSUE), null, false));
            case DATE_SWAP_SAME_HISTORY -> planted.add(new Planted(issue, cases, null, null, true));
            case LICENCE_IN_TRN, MISSING_TRIM -> planted.add(new Planted(new Cause("mapping", TRN), cases, entry(good, TRN), null, false));
            case LOOKUP_MISSING -> planted.add(new Planted(new Cause("mapping", COUNTRY), cases, null, null, true));
            case BAD_RECORD_UNFIXABLE -> planted.add(new Planted(new Cause("source_record", "client:" + badClient + ":trn"), cases, null, null, true));
            case BAD_RECORD_SEPARATORS -> planted.add(new Planted(new Cause("source_record", "client:" + badClient + ":trn"), cases, null,
                    new BatchAnswer.RecordPatch("client:" + badClient, "trn", badTrnFix), false));
            case AMBIGUOUS -> planted.add(new Planted(new Cause("mapping", TRN), cases, null, null, true));
            case MIXED -> {
                Set<String> dateCases = new LinkedHashSet<>(), omanCases = new LinkedHashSet<>();
                for (ObjectNode d : batchDocs) {
                    String id = d.get("doc_no").asText();
                    if (!faultyCases.contains(id)) continue;
                    if (omanClients.contains(d.get("customer").asText())) omanCases.add(id);
                    else dateCases.add(id);
                }
                planted.add(new Planted(issue, dateCases, entry(good, ISSUE), null, false));
                planted.add(new Planted(new Cause("mapping", COUNTRY), omanCases, null, null, true));
                // Two kinds of edit after export: a changed payable amount and a changed type code. Each is one unknown group.
                Set<String> amount = new LinkedHashSet<>(), typeCode = new LinkedHashSet<>();
                int k = 0;
                for (String id : editedIds) {
                    if (cases.contains(id)) (k % 2 == 0 ? amount : typeCode).add(id);
                    k++;
                }
                planted.add(new Planted(new Cause("unknown", null), amount, null, null, true));
                planted.add(new Planted(new Cause("unknown", null), typeCode, null, null, true));
            }
        }
        return new Scenario(fault, dir.resolve("tenant"), batch, current, previous, planted, wrongHistory, history);
    }

    static Tenant tenant(Path dir) {
        try {
            return new Tenant(dir);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static MapEntry entry(List<MapEntry> map, String path) {
        return map.stream().filter(e -> e.path().equals(path)).findFirst().orElseThrow();
    }

    private static ObjectNode pick(Random rng, List<ObjectNode> clients, Predicate<ObjectNode> ok) {
        List<ObjectNode> pool = clients.stream().filter(ok).toList();
        return pool.get(rng.nextInt(pool.size()));
    }

    private static LocalDate date(Random rng, int minDay, int maxDay) {
        return LocalDate.of(2026, 1 + rng.nextInt(12), minDay + rng.nextInt(maxDay - minDay + 1));
    }

    private static void write(Path file, byte[] bytes) {
        try {
            Files.createDirectories(file.getParent());
            Files.write(file, bytes);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
