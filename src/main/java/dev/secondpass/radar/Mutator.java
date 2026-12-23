package dev.secondpass.radar;

import dev.secondpass.doc.Edit;
import dev.secondpass.doc.InvoiceDoc;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Makes small changes to a real document, to find out where two rule versions disagree.
 * "Blind" changes know nothing about the rules. "Guided" changes read the rules that changed
 * and try the values those rules mention, in the fields those rules look at.
 */
public final class Mutator {
    public record Variant(String arm, List<Edit> edits) {}

    private static final Pattern LITERAL = Pattern.compile("'([^']{1,40})'");
    private static final Pattern NAME = Pattern.compile("(?:cbc|cac):([A-Za-z]+)|@([A-Za-z]+)");

    /** What one changed rule looks at: element and attribute names, and the values it compares with. */
    public record Hint(Set<String> names, Set<String> literals) {
        public static Hint of(String logic) {
            Set<String> names = new LinkedHashSet<>(), literals = new LinkedHashSet<>();
            Matcher n = NAME.matcher(logic);
            while (n.find()) names.add(n.group(1) != null ? n.group(1) : "@" + n.group(2));
            Matcher l = LITERAL.matcher(logic);
            while (l.find()) {
                literals.add(l.group(1));
                // a list written as one string, such as ' BHD IQD JOD ', is also tried word by word
                if (l.group(1).strip().contains(" ")) for (String word : l.group(1).strip().split("\\s+")) literals.add(word);
            }
            return new Hint(names, literals);
        }
    }

    /** Every one-step change this class knows, in a fixed order. */
    public static List<Variant> singles(InvoiceDoc doc, Map<String, Set<String>> donors, List<Hint> hints) {
        List<Variant> out = new ArrayList<>();
        for (String element : doc.elements()) {
            out.add(new Variant("blind", List.of(Edit.remove(element))));
            out.add(new Variant("blind", List.of(Edit.duplicate(element))));
        }
        doc.leaves().forEach((path, value) -> {
            boolean attribute = path.contains("/@");
            if (attribute) out.add(new Variant("blind", List.of(Edit.remove(path))));
            Set<String> tried = new LinkedHashSet<>();
            tried.add(value);
            if (tried.add("")) out.add(new Variant("blind", List.of(Edit.set(path, ""))));
            for (String donor : donors.getOrDefault(donorKey(doc, path), Set.of())) {
                if (tried.add(donor)) out.add(new Variant("blind", List.of(Edit.set(path, donor))));
            }
            for (String n : numeric(value)) {
                if (tried.add(n)) out.add(new Variant("blind", List.of(Edit.set(path, n))));
            }
            String name = leafName(path);
            int guided = 0;
            for (Hint h : hints) {
                if (!h.names().contains(name)) continue;
                for (String literal : h.literals()) {
                    if (guided < 60 && tried.add(literal)) {
                        out.add(new Variant("guided", List.of(Edit.set(path, literal))));
                        guided++;
                    }
                }
            }
        });
        return out;
    }

    /**
     * For each changed rule, the changes that touch what that rule looks at. Two of them from the
     * same rule are tried together, because many rules compare one field with another.
     */
    public static List<List<Edit>> guidedPools(InvoiceDoc doc, List<Hint> hints) {
        List<List<Edit>> pools = new ArrayList<>();
        Map<String, String> leaves = doc.leaves();
        List<String> elements = doc.elements();
        for (Hint h : hints) {
            List<Edit> pool = new ArrayList<>();
            for (String element : elements) {
                if (!h.names().contains(leafName(element))) continue;
                pool.add(Edit.remove(element));
                pool.add(Edit.duplicate(element));
            }
            leaves.forEach((path, value) -> {
                if (!h.names().contains(leafName(path))) return;
                int n = 0;
                for (String literal : h.literals()) if (n++ < 40 && !literal.equals(value)) pool.add(Edit.set(path, literal));
                for (String x : numeric(value)) pool.add(Edit.set(path, x));
                pool.add(Edit.set(path, ""));
            });
            if (pool.size() > 1) pools.add(pool);
        }
        return pools;
    }

    public static String donorKey(InvoiceDoc doc, String path) {
        return doc.docType() + "|" + InvoiceDoc.generic(path).replaceFirst("^/[^/]+", "");
    }

    private static String leafName(String path) {
        String last = path.substring(path.lastIndexOf('/') + 1).replaceAll("\\[\\d+]", "");
        return last.startsWith("@") ? last : last.substring(last.indexOf(':') + 1);
    }

    private static List<String> numeric(String value) {
        try {
            BigDecimal v = new BigDecimal(value);
            return List.of(v.add(new BigDecimal("0.01")).toPlainString(), v.subtract(new BigDecimal("0.01")).toPlainString(),
                    v.add(new BigDecimal("0.03")).toPlainString(), v.negate().toPlainString(), "0",
                    v.add(BigDecimal.ONE).toPlainString(), v.add(new BigDecimal("0.001")).toPlainString());
        } catch (NumberFormatException e) {
            return List.of();
        }
    }

    private Mutator() {}
}
