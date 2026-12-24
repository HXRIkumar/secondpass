package dev.secondpass.proof;

import java.math.BigDecimal;
import java.util.List;

/** How two invoice values are compared: as text after trimming, or as numbers when both are numbers. */
public final class Values {
    private Values() {}

    public static boolean same(String a, String b) {
        if (a == null || b == null) return a == null && b == null;
        String x = a.strip(), y = b.strip();
        if (x.equals(y)) return true;
        BigDecimal p = decimal(x), q = decimal(y);
        return p != null && q != null && p.compareTo(q) == 0;
    }

    public static BigDecimal decimal(String s) {
        if (s == null || !s.strip().matches("-?\\d+(\\.\\d+)?")) return null;
        return new BigDecimal(s.strip());
    }

    private static final List<String> IDENTITY = List.of(
            "cac:PartyTaxScheme/cbc:CompanyID", "cac:PartyLegalEntity/cbc:CompanyID", "cbc:EndpointID",
            "cac:PartyIdentification/cbc:ID", "cac:PayeeFinancialAccount/cbc:ID", "cac:FinancialInstitutionBranch/cbc:ID",
            "cac:PartyLegalEntity/cbc:RegistrationName", "cac:PartyName/cbc:Name");

    /** Tax numbers, registration numbers, legal names, network addresses and bank accounts: values that say who someone is. */
    public static boolean identity(String path) {
        String g = dev.secondpass.doc.InvoiceDoc.generic(dev.secondpass.doc.InvoiceDoc.elementOf(path));
        return IDENTITY.stream().anyMatch(g::endsWith);
    }
}
