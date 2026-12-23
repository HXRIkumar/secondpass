package dev.secondpass.sourcefix;

import com.fasterxml.jackson.databind.JsonNode;
import dev.secondpass.tenant.Connector.MapEntry;
import dev.secondpass.tenant.Transforms;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The closed space of replacement entries for one field-map entry: other transforms from the contract's
 * list, other source fields of the records linked to the invoices, and both together. No free constants.
 */
final class Candidates {
    private Candidates() {}

    /** A replacement entry and how far it is from the current one (smaller is a smaller change). */
    record Candidate(MapEntry entry, int cost) {}

    private static final List<String> ORDERS = List.of("dMy", "Mdy", "yMd", "ydM", "Myd", "dyM");
    private static final List<String> SEPARATORS = List.of("/", "-", ".", " ", "");

    /** Every transform from the contract's list with the parameters worth trying. Lookups use the tenant's own tables. */
    static List<String> transforms(Set<String> lookupTables) {
        List<String> out = new ArrayList<>(List.of("identity", "trim", "upper"));
        for (int n = 0; n <= 4; n++) out.add("decimal:" + n);
        for (String order : ORDERS) {
            for (String sep : SEPARATORS) {
                for (int widths = 0; widths < 4; widths++) {
                    StringBuilder p = new StringBuilder();
                    for (char c : order.toCharArray()) {
                        if (!p.isEmpty()) p.append(sep);
                        p.append(switch (c) {
                            case 'd' -> (widths & 1) == 0 ? "dd" : "d";
                            case 'M' -> (widths & 2) == 0 ? "MM" : "M";
                            default -> "yyyy";
                        });
                    }
                    out.add("date:" + p);
                }
            }
        }
        for (String t : lookupTables) out.add("lookup:" + t);
        return out;
    }

    /**
     * Candidates for {@code current}, cheapest first. {@code fields} maps each record type reachable from the
     * group's invoices to its field names ({@code [*]} for arrays); the current record type is tried first.
     */
    static List<Candidate> forEntry(MapEntry current, Map<String, Set<String>> fields, Set<String> lookupTables) {
        String via = via(current);
        List<String> vias = transforms(lookupTables);
        List<String> froms = new ArrayList<>();
        froms.add(current.from());
        String type = type(current.from());
        for (String f : fields.getOrDefault(type, Set.of())) addFrom(froms, current, type + "." + f);
        fields.forEach((t, fs) -> {
            if (!t.equals(type)) for (String f : fs) addFrom(froms, current, t + "." + f);
        });
        List<Candidate> out = new ArrayList<>();
        for (String from : froms) {
            for (String v : vias) {
                if (from.equals(current.from()) && v.equals(via)) continue;
                MapEntry e = new MapEntry(current.path(), from, v);
                out.add(new Candidate(e, cost(current, e)));
            }
        }
        out.sort(Comparator.comparingInt(Candidate::cost));
        return out;
    }

    /** A source field fits when it binds the same number of repeated steps, over the same array, as the current one. */
    private static void addFrom(List<String> froms, MapEntry current, String from) {
        if (froms.contains(from)) return;
        int stars = count(current.path());
        if (count(from) != stars) return;
        if (stars > 0 && !arrayPrefix(from).equals(arrayPrefix(current.from()))) return;
        froms.add(from);
    }

    /** Smaller is a smaller change: a new transform costs 1 (a date pattern by how much of it changed), a new source field 2, a field of another record 4. */
    static int cost(MapEntry current, MapEntry e) {
        int c = 0;
        if (!e.from().equals(current.from())) c += type(e.from()).equals(type(current.from())) ? 2 : 4;
        String a = via(current), b = via(e);
        if (!a.equals(b)) {
            if (Transforms.name(a).equals("date") && Transforms.name(b).equals("date")) c += dateDistance(Transforms.arg(a), Transforms.arg(b));
            else c += Transforms.name(a).equals(Transforms.name(b)) ? 1 : 2;
        }
        return c;
    }

    /** One point each for a different order of day, month and year, a different separator, and each field written at a different width. */
    static int dateDistance(String a, String b) {
        int d = 0;
        if (!letters(a, true).equals(letters(b, true))) d++;
        if (!separator(a).equals(separator(b))) d++;
        for (char c : new char[] {'d', 'M', 'y'}) if (width(a, c) != width(b, c)) d++;
        return Math.max(d, 1);
    }

    /** Field names of a record, with {@code [*]} standing for any array index. */
    static Set<String> fieldsOf(JsonNode node) {
        Set<String> out = new LinkedHashSet<>();
        collect(node, "", out);
        return out;
    }

    private static void collect(JsonNode n, String prefix, Set<String> out) {
        if (n.isObject()) {
            n.properties().forEach(e -> collect(e.getValue(), prefix.isEmpty() ? e.getKey() : prefix + "." + e.getKey(), out));
        } else if (n.isArray()) {
            for (JsonNode item : n) collect(item, prefix + "[*]", out);
        } else if (!prefix.isEmpty()) {
            out.add(prefix);
        }
    }

    static String via(MapEntry e) {
        return e.via() == null ? "identity" : e.via();
    }

    static String type(String from) {
        int dot = from == null ? -1 : from.indexOf('.');
        return dot < 0 ? "" : from.substring(0, dot);
    }

    private static int count(String s) {
        int n = 0;
        for (int i = s.indexOf("[*]"); i >= 0; i = s.indexOf("[*]", i + 3)) n++;
        return n;
    }

    private static String arrayPrefix(String from) {
        return from.substring(0, from.lastIndexOf("[*]"));
    }

    private static String letters(String p, boolean distinct) {
        StringBuilder sb = new StringBuilder();
        for (char c : p.toCharArray()) {
            if (Character.isLetter(c) && (!distinct || sb.isEmpty() || sb.charAt(sb.length() - 1) != c)) sb.append(c);
        }
        return sb.toString();
    }

    private static String separator(String p) {
        for (char c : p.toCharArray()) if (!Character.isLetter(c)) return String.valueOf(c);
        return "";
    }

    private static int width(String p, char field) {
        int n = 0;
        for (char c : p.toCharArray()) if (c == field) n++;
        return n;
    }
}
