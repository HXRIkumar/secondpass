package dev.secondpass.sourcefix;

import dev.secondpass.doc.InvoiceDoc;
import dev.secondpass.rules.Finding;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Turns where an official rule says it failed into the project's invoice addresses. */
final class Addresses {
    private Addresses() {}

    private static final Pattern STEP = Pattern.compile(
            "\\G/(?:\\*:)?(?:([A-Za-z]+):)?([A-Za-z][A-Za-z0-9_]*)(?:\\[namespace-uri\\(\\)='([^']*)'\\])?(?:\\[(\\d+)\\])?");
    private static final Pattern ATTRIBUTE = Pattern.compile("\\G/@([A-Za-z_][A-Za-z0-9_.-]*)");
    private static final Pattern XSD_ELEMENT = Pattern.compile("Element '([a-z]{3}):([A-Za-z0-9]+)'");
    private static final Pattern XSD_QNAME = Pattern.compile("\\{\"([^\"]*)\":([A-Za-z0-9]+)}");
    private static final Pattern XSD_VALUE = Pattern.compile("'([^']*)' is not a valid value");

    /**
     * The invoice addresses a finding points at. A rule location becomes one address. A structure (XSD)
     * finding has no location, so the element names and the value its message quotes are looked up in the invoice.
     */
    static List<String> of(Finding f, InvoiceDoc doc) {
        String loc = f.location();
        if (loc != null && !loc.isBlank() && !loc.equals("/")) {
            String a = fromLocation(loc);
            return a == null ? List.of() : List.of(a);
        }
        Set<String> out = new LinkedHashSet<>();
        Set<String> names = new LinkedHashSet<>();
        Matcher m = XSD_ELEMENT.matcher(f.text());
        while (m.find()) names.add(m.group(1) + ":" + m.group(2));
        m = XSD_QNAME.matcher(f.text());
        while (m.find()) names.add(prefix(m.group(1)) + ":" + m.group(2));
        if (!names.isEmpty()) {
            for (String e : doc.elements()) if (names.contains(lastStep(e))) out.add(e);
        }
        m = XSD_VALUE.matcher(f.text());
        if (m.find()) {
            String value = m.group(1).strip();
            for (Map.Entry<String, String> leaf : doc.leaves().entrySet()) {
                if (leaf.getValue().equals(value) && !leaf.getKey().contains("/@")) out.add(leaf.getKey());
            }
        }
        return new ArrayList<>(out);
    }

    /** {@code /*:Invoice[namespace-uri()='...'][1]/*:AccountingCustomerParty[namespace-uri()='...'][1]} to {@code /Invoice/cac:AccountingCustomerParty[1]}. */
    static String fromLocation(String location) {
        StringBuilder sb = new StringBuilder();
        Matcher m = STEP.matcher(location);
        int at = 0;
        boolean root = true;
        while (at < location.length()) {
            m.region(at, location.length());
            if (m.lookingAt()) {
                String local = m.group(2);
                String prefix = m.group(3) != null ? prefix(m.group(3)) : m.group(1);
                if (root) {
                    sb.append('/').append(local);
                    root = false;
                } else {
                    if (prefix == null || prefix.equals("x")) return sb.isEmpty() ? null : sb.toString();
                    sb.append('/').append(prefix).append(':').append(local).append('[').append(m.group(4) == null ? "1" : m.group(4)).append(']');
                }
                at = m.end();
                continue;
            }
            Matcher a = ATTRIBUTE.matcher(location);
            a.region(at, location.length());
            if (a.lookingAt() && !root) {
                sb.append("/@").append(a.group(1));
                at = a.end();
                continue;
            }
            break; // a step this reader does not understand: keep the part that was understood
        }
        return sb.isEmpty() ? null : sb.toString();
    }

    private static String prefix(String namespace) {
        return switch (namespace) {
            case InvoiceDoc.CBC -> "cbc";
            case InvoiceDoc.CAC -> "cac";
            case InvoiceDoc.EXT -> "ext";
            default -> "x";
        };
    }

    /** {@code .../cac:Party[1]/cbc:CompanyID[2]} to {@code cbc:CompanyID}; an attribute step stays {@code @name}. */
    static String lastStep(String path) {
        return path.substring(path.lastIndexOf('/') + 1).replaceAll("\\[\\d+]", "");
    }

    /** The name a rule's test would use for the last step: {@code CompanyID} or {@code schemeID}. */
    static String localName(String path) {
        String s = lastStep(path);
        if (s.startsWith("@")) return s.substring(1);
        int c = s.indexOf(':');
        return c < 0 ? s : s.substring(c + 1);
    }
}
