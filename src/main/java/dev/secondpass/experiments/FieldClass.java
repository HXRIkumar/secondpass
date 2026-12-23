package dev.secondpass.experiments;

import java.util.LinkedHashMap;
import java.util.Map;

/** Sorts invoice fields into a few kinds, so "the validator accepted X%" can be broken down honestly. */
final class FieldClass {
    static final Map<String, String> DEFINITIONS = new LinkedHashMap<>();

    static {
        DEFINITIONS.put("identity", "Who a party is: tax number, legal registration number, network address, other party identifiers, bank account.");
        DEFINITIONS.put("amount", "Money, percentages, quantities and prices.");
        DEFINITIONS.put("code", "Values from a fixed list: country, currency, tax category, unit, scheme and type codes, true/false flags.");
        DEFINITIONS.put("date", "Dates and times.");
        DEFINITIONS.put("reference", "Document numbers and references: invoice number, order, contract, line number.");
        DEFINITIONS.put("party_text", "Names, addresses and contact details of a party.");
        DEFINITIONS.put("free_text", "Notes, descriptions and reasons. No rule set could check these against anything.");
    }

    static String of(String field) {
        String leaf = field.substring(field.lastIndexOf('/') + 1);
        String parent = field.substring(0, field.lastIndexOf('/'));
        if (leaf.equals("@schemeID") || leaf.equals("@unitCode") || leaf.equals("@currencyID") || leaf.startsWith("@list")
                || leaf.equals("@schemeAgencyID") || leaf.equals("@mimeCode")) return "code";
        if (leaf.startsWith("@")) return "free_text";
        if (leaf.equals("cbc:CompanyID") || leaf.equals("cbc:EndpointID") || leaf.equals("cbc:PrimaryAccountNumberID")
                || leaf.equals("cbc:NetworkID")
                || (leaf.equals("cbc:ID") && (parent.endsWith("cac:PartyIdentification") || parent.endsWith("FinancialAccount")
                || parent.endsWith("cac:FinancialInstitutionBranch") || parent.endsWith("cac:PaymentMandate")))) return "identity";
        if (leaf.endsWith("Amount") || leaf.endsWith("Quantity") || leaf.equals("cbc:Percent") || leaf.endsWith("Numeric")) return "amount";
        if (leaf.endsWith("Date") || leaf.endsWith("Time")) return "date";
        if (leaf.endsWith("Code") || leaf.endsWith("Indicator") || leaf.equals("cbc:CustomizationID") || leaf.equals("cbc:ProfileID")
                || leaf.equals("cbc:ProfileExecutionID") || leaf.equals("cbc:CompanyLegalForm")
                || (leaf.equals("cbc:ID") && (parent.endsWith("TaxCategory") || parent.endsWith("cac:TaxScheme")))) return "code";
        if (leaf.equals("cbc:ID") || leaf.equals("cbc:UUID") || leaf.equals("cbc:LineID") || leaf.equals("cbc:BuyerReference")
                || leaf.equals("cbc:SalesOrderID") || leaf.equals("cbc:AccountingCost") || leaf.equals("cbc:PaymentID")) return "reference";
        if (parent.contains("cac:PostalAddress") || parent.contains("cac:Address") || parent.contains("cac:Contact")
                || parent.contains("cac:PartyName") || parent.contains("cac:PartyLegalEntity") || leaf.equals("cbc:HolderName")
                || parent.contains("cac:DeliveryLocation") || parent.contains("cac:AddressLine")) return "party_text";
        return "free_text";
    }

    private FieldClass() {}
}
