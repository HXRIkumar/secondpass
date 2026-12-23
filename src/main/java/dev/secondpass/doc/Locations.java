package dev.secondpass.doc;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Turns the location a rule engine reports into the address form used everywhere else. */
public final class Locations {
    private Locations() {}

    private static final Pattern STEP = Pattern.compile("\\*:([A-Za-z0-9_]+)\\[namespace-uri\\(\\)='([^']*)'\\]\\[(\\d+)\\]|@([A-Za-z0-9_:]+)");

    /** Null when the location is not an element or attribute of the invoice. */
    public static String address(String location) {
        if (location == null || location.isBlank()) return null;
        StringBuilder sb = new StringBuilder();
        boolean root = true;
        for (String part : location.split("/")) {
            if (part.isEmpty()) continue;
            Matcher m = STEP.matcher(part);
            if (!m.matches()) return null;
            if (m.group(4) != null) {
                sb.append("/@").append(m.group(4));
            } else if (root) {
                sb.append('/').append(m.group(1));
            } else {
                String prefix = switch (m.group(2)) {
                    case InvoiceDoc.CBC -> "cbc";
                    case InvoiceDoc.CAC -> "cac";
                    case InvoiceDoc.EXT -> "ext";
                    default -> null;
                };
                if (prefix == null) return null;
                sb.append('/').append(prefix).append(':').append(m.group(1)).append('[').append(m.group(3)).append(']');
            }
            root = false;
        }
        return sb.isEmpty() ? null : sb.toString();
    }
}
