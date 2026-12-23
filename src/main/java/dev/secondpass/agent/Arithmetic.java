package dev.secondpass.agent;

import dev.secondpass.doc.InvoiceDoc;
import dev.secondpass.doc.Locations;
import dev.secondpass.proof.Checker;
import dev.secondpass.proof.Op;
import dev.secondpass.proof.Proof;
import dev.secondpass.proof.Values;
import dev.secondpass.rules.Finding;
import dev.secondpass.rules.Report;
import dev.secondpass.tenant.Evidence;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Looks for an amount that is wrong while the other numbers of the same invoice say what it should be.
 * Candidates are small formulas over those other numbers (a copy, a sum over lines, a + b, a - b + c, a * b, a * b / 100).
 * A candidate counts only if writing it removes failures and adds none, and it is chosen only if no rival
 * change touches the same failures without being strictly weaker. Between an amount the failing rule defines
 * ("payable = inclusive + rounding") and one of its inputs, the defined amount is the one recomputed.
 * Two equally good repairs mean: ask a person.
 */
final class Arithmetic {
    private static final int MAX_TARGETS = 12, MAX_VALUES = 160;

    private record Hit(String path, String value, String expr, Set<String> removed, boolean defined) {}

    private Arithmetic() {}

    static Op find(Checker checker, Evidence ev, InvoiceDoc doc, Report report, List<Op> taken) {
        Set<String> before = Checker.fatal(report);
        Map<String, BigDecimal> numbers = new LinkedHashMap<>();
        doc.leaves().forEach((path, text) -> {
            String name = name(path);
            if (path.contains("/@") || !(name.endsWith("Amount") || name.endsWith("Quantity") || name.endsWith("Percent") || name.endsWith("Numeric"))) return;
            BigDecimal v = Values.decimal(text);
            if (v != null) numbers.put(path, v);
        });
        Set<String> fed = new LinkedHashSet<>();
        for (Evidence.Mapped m : ev.mapped(doc.docType())) if (m.ref() != null) fed.add(m.path());

        List<String> targets = new ArrayList<>();
        for (Finding f : report.findings()) {
            if (!f.fatal()) continue;
            String address = Locations.address(f.location());
            if (address == null) continue;
            for (String path : numbers.keySet()) {
                if (!name(path).endsWith("Amount") || targets.contains(path) || fed.contains(path)) continue;
                if (taken.stream().anyMatch(o -> o.path().equals(path))) continue;
                if (Kernel.concerns(path, address, f.test())) targets.add(path);
            }
        }
        if (targets.size() > MAX_TARGETS) targets = targets.subList(0, MAX_TARGETS);
        // Amounts a failing rule writes as "amount = formula over the others": the rule itself says these are the computed ones.
        Set<String> defined = new LinkedHashSet<>();
        for (Finding f : report.findings()) {
            if (!f.fatal() || f.test() == null) continue;
            String address = Locations.address(f.location());
            if (address == null) continue;
            for (String path : targets) {
                boolean left = java.util.regex.Pattern.compile(java.util.regex.Pattern.quote(name(path)) + "\\s*\\)*\\s*=").matcher(f.test()).find();
                if (left && Kernel.concerns(path, address, f.test())) defined.add(path);
            }
        }

        // Trial copies are made one after another (the document is not safe to read from two threads); the rule checks run side by side.
        record Trial(String path, String value, String expr, InvoiceDoc doc) {}
        List<Trial> trials = new ArrayList<>();
        for (String target : targets) {
            for (Map.Entry<String, String> c : candidates(target, numbers).entrySet()) {
                InvoiceDoc trial = checker.trial(doc, target, c.getKey());
                if (trial != null) trials.add(new Trial(target, c.getKey(), c.getValue(), trial));
            }
        }
        List<Hit> hits = trials.parallelStream().map(t -> {
            Set<String> after = Checker.fatal(checker.validate(t.doc()));
            if (!before.containsAll(after) || after.size() == before.size()) return null;
            Set<String> removed = new LinkedHashSet<>(before);
            removed.removeAll(after);
            return new Hit(t.path(), t.value(), t.expr(), removed, defined.contains(t.path()));
        }).filter(java.util.Objects::nonNull).toList();
        Hit best = null;
        for (Hit h : hits) {
            boolean beaten = false;
            for (Hit g : hits) {
                if (g == h || g.path.equals(h.path) && g.value.equals(h.value)) continue;
                boolean overlap = g.removed.stream().anyMatch(h.removed::contains);
                boolean weaker = h.removed.containsAll(g.removed) && g.removed.size() < h.removed.size();
                if (overlap && !weaker && !(h.defined && !g.defined)) beaten = true;
            }
            if (!beaten && (best == null || h.removed.size() > best.removed.size())) best = h;
        }
        if (best == null) return null;
        // Written the way the invoice wrote the old amount: no more decimals than it used, unless the value needs them.
        BigDecimal value = new BigDecimal(best.value).stripTrailingZeros();
        int scale = Math.max(0, Math.min(2, numbers.get(best.path).scale()));
        if (value.scale() < scale) value = value.setScale(scale);
        return Op.set(best.path, value.toPlainString(), Proof.compute(best.expr));
    }

    /** Value to formula, simplest formulas first; values equal to what the invoice already holds are left out. */
    private static Map<String, String> candidates(String target, Map<String, BigDecimal> numbers) {
        Map<String, String> out = new LinkedHashMap<>();
        BigDecimal now = numbers.get(target);
        Map<String, BigDecimal> others = new LinkedHashMap<>(numbers);
        others.remove(target);

        Map<String, BigDecimal> amounts = new LinkedHashMap<>();
        others.forEach((p, v) -> { if (name(p).endsWith("Amount")) amounts.put(p, v); });
        Map<String, BigDecimal> sums = new LinkedHashMap<>();
        for (String p : amounts.keySet()) {
            for (String pattern : patterns(p)) {
                if (sums.containsKey("sum(" + pattern + ")")) continue;
                java.util.regex.Pattern re = java.util.regex.Pattern.compile(java.util.regex.Pattern.quote(pattern).replace("[*]", "\\E\\[\\d+]\\Q"));
                List<BigDecimal> parts = others.entrySet().stream().filter(e -> re.matcher(e.getKey()).matches()).map(Map.Entry::getValue).toList();
                if (parts.size() >= 2) sums.put("sum(" + pattern + ")", parts.stream().reduce(BigDecimal.ZERO, BigDecimal::add));
            }
        }
        String parent = target.substring(0, target.lastIndexOf('/'));
        Map<String, BigDecimal> siblings = new LinkedHashMap<>();
        Map<String, BigDecimal> near = new LinkedHashMap<>();
        others.forEach((p, v) -> {
            if (p.startsWith(parent + "/") && p.indexOf('/', parent.length() + 1) < 0) siblings.put(p, v);
            if (p.startsWith(parent + "/")) near.put(p, v);
        });
        Map<String, BigDecimal> header = new LinkedHashMap<>(sums);
        amounts.forEach((p, v) -> { if (p.split("/").length <= 4) header.put(p, v); });

        amounts.forEach((p, v) -> put(out, now, v, p));
        sums.forEach((e, v) -> put(out, now, v, e));
        List<Map.Entry<String, BigDecimal>> h = new ArrayList<>(header.entrySet());
        for (var a : h) for (var b : h) {
            if (a == b) continue;
            put(out, now, a.getValue().add(b.getValue()), a.getKey() + " + " + b.getKey());
            put(out, now, a.getValue().subtract(b.getValue()), a.getKey() + " - " + b.getKey());
        }
        List<Map.Entry<String, BigDecimal>> n = new ArrayList<>(near.entrySet());
        for (var a : n) for (var b : n) {
            if (a.getKey().compareTo(b.getKey()) >= 0) continue;
            BigDecimal product = a.getValue().multiply(b.getValue());
            put(out, now, product, a.getKey() + " * " + b.getKey());
            put(out, now, product.divide(BigDecimal.valueOf(100)), a.getKey() + " * " + b.getKey() + " / 100");
        }
        List<Map.Entry<String, BigDecimal>> s = new ArrayList<>(siblings.entrySet());
        for (var e : sums.entrySet()) s.add(e);
        for (var a : s) for (var b : s) for (var c : s) {
            if (a == b || b == c || a == c) continue;
            put(out, now, a.getValue().subtract(b.getValue()).add(c.getValue()), a.getKey() + " - " + b.getKey() + " + " + c.getKey());
        }
        for (var a : n) for (var b : n) for (var c : n) {
            if (a.getKey().compareTo(b.getKey()) >= 0 || c == a || c == b || !name(c.getKey()).endsWith("Amount")) continue;
            BigDecimal product = a.getValue().multiply(b.getValue());
            put(out, now, product.subtract(c.getValue()), a.getKey() + " * " + b.getKey() + " - " + c.getKey());
            put(out, now, product.add(c.getValue()), a.getKey() + " * " + b.getKey() + " + " + c.getKey());
        }
        return out;
    }

    private static void put(Map<String, String> out, BigDecimal now, BigDecimal value, String expr) {
        if (out.size() >= MAX_VALUES) return;
        BigDecimal rounded = value.setScale(2, RoundingMode.HALF_UP);
        if (rounded.signum() < 0 || now != null && rounded.compareTo(now) == 0) return;
        out.putIfAbsent(rounded.toPlainString(), "round(" + expr + ", 2)");
    }

    /** The address with one repeating step opened up, for every step: the shapes a sum can run over. */
    private static List<String> patterns(String path) {
        List<String> out = new ArrayList<>();
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\[\\d+]").matcher(path);
        while (m.find()) out.add(path.substring(0, m.start()) + "[*]" + path.substring(m.end()));
        return out;
    }

    private static String name(String path) {
        return path.substring(path.lastIndexOf('/') + 1).replaceAll("\\[\\d+]", "");
    }
}
