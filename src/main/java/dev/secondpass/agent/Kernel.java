package dev.secondpass.agent;

import dev.secondpass.doc.InvoiceDoc;
import dev.secondpass.doc.Locations;
import dev.secondpass.proof.Checker;
import dev.secondpass.proof.OffMap;
import dev.secondpass.proof.Op;
import dev.secondpass.proof.Proof;
import dev.secondpass.proof.Values;
import dev.secondpass.rules.Finding;
import dev.secondpass.rules.Report;
import dev.secondpass.tenant.Evidence;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The part of a correction that needs no language model. It looks for proofs by search: compare the invoice
 * with what the tenant's own records and mapping say, try other readings of the same record when the mapped
 * one is rejected, and try the fixed values a rule names. Every proposal still goes through the checker.
 */
public final class Kernel {
    /** What the search found for one failure that it could not fix: said to the model and, without a model, to a person. */
    public record Open(String ruleId, String address, String text, List<String> fields, String note) {}

    public record Result(Checker.Result checked, List<Op> ops, List<Open> open, Map<String, String> causes) {}

    private final Checker checker;
    private final Evidence ev;
    private final boolean search, allDrift;

    /**
     * @param search   false turns the search off: the given changes are checked and nothing is looked for
     * @param allDrift true also repairs mapped values that differ from the records where no rule complains
     */
    public Kernel(Checker checker, Evidence ev, boolean search, boolean allDrift) {
        this.checker = checker;
        this.ev = ev;
        this.search = search;
        this.allDrift = allDrift;
    }

    public Result run(InvoiceDoc original, List<Op> given) {
        String docType = original.docType();
        List<Op> ops = new ArrayList<>(given);
        Map<String, String> causes = new LinkedHashMap<>();
        if (!search) {
            Checker.Result only = checker.check(original, ops);
            return new Result(only, kept(only), open(only, docType), causes);
        }
        Report first = checker.validate(original);
        Set<String> implicated = implicated(first, docType);

        // 1. Where the invoice differs from what the tenant's own data says.
        for (Evidence.Mapped m : ev.mapped(docType)) {
            if (taken(ops, m.path()) || m.error() != null) continue;
            if (!allDrift && !implicated.contains(m.path())) continue;
            String now = original.get(m.path());
            if (m.value() == null || m.value().isBlank()) {
                if (now != null) ops.add(Op.remove(m.path(), Proof.unbacked()));
            } else if (now == null) {
                ops.add(Op.add(m.path(), m.value(), Proof.record(m.ref() == null ? "field_map" : m.ref(), m.field(), m.entry().via())));
            } else if (!Values.same(now, m.value())) {
                ops.add(Op.set(m.path(), m.value(), Proof.record(m.ref() == null ? "field_map" : m.ref(), m.field(), m.entry().via())));
            }
        }
        Checker.Result r = checker.check(original, ops);
        ops = kept(r);

        // 2. The mapped value is in the invoice and is rejected: is there exactly one other reading of the same record?
        if (!r.report().passes()) {
            for (Evidence.Mapped m : relevant(r.report(), docType)) {
                if (m.ref() == null || taken(ops, m.path())) continue;
                OffMap.Found found = checker.offMap(r.doc(), m.path());
                if (found.value() == null) continue;
                Proof proof = Proof.record(m.ref(), found.field(), found.via());
                ops.add(r.doc().exists(m.path()) ? Op.set(m.path(), found.value(), proof) : Op.add(m.path(), found.value(), proof));
                causes.put(m.path(), "mapping|" + m.entry().path());
            }
            r = checker.check(original, ops);
            ops = kept(r);
        }

        // 3. A rule that names the only value it accepts.
        if (!r.report().passes()) {
            Set<String> before = Checker.fatal(r.report());
            for (Finding f : r.report().findings()) {
                if (!f.fatal()) continue;
                String address = Locations.address(f.location());
                if (address == null) continue;
                Set<String> literals = Checker.literals(f.test());
                if (literals.isEmpty() || literals.size() > 40) continue;
                List<Op> hits = new ArrayList<>();
                for (String path : targets(r.doc(), address, f.test())) {
                    if (taken(ops, path) || mapped(path, docType) != null && mapped(path, docType).ref() != null) continue;
                    for (String lit : literals) {
                        Op op = r.doc().exists(path) ? Op.set(path, lit, Proof.rule(f.ruleId())) : Op.add(path, lit, Proof.rule(f.ruleId()));
                        if (checker.improves(r.doc(), op, lit, before)) hits.add(op);
                    }
                }
                if (hits.size() == 1) ops.add(hits.get(0));
            }
            r = checker.check(original, ops);
            ops = kept(r);
        }

        // 4. A number that the other numbers of the same invoice decide.
        for (int pass = 0; pass < 8 && !r.report().passes(); pass++) {
            Op op = Arithmetic.find(checker, ev, r.doc(), r.report(), ops);
            if (op == null) break;
            ops.add(op);
            r = checker.check(original, ops);
            ops = kept(r);
            if (!ops.contains(op)) break;
        }
        return new Result(r, ops, open(r, docType), causes);
    }

    private static boolean taken(List<Op> ops, String path) {
        return ops.stream().anyMatch(o -> o.path().equals(path));
    }

    private static List<Op> kept(Checker.Result r) {
        return new ArrayList<>(r.accepted().stream().map(Checker.Verdict::op).toList());
    }

    private Evidence.Mapped mapped(String path, String docType) {
        return ev.mapped(docType).stream().filter(m -> m.path().equals(path)).findFirst().orElse(null);
    }

    private static final Pattern NAME = Pattern.compile("(?:cbc|cac):[A-Za-z]+|@[A-Za-z]+");

    static Set<String> names(String test) {
        Set<String> out = new LinkedHashSet<>();
        if (test == null) return out;
        Matcher m = NAME.matcher(test);
        while (m.find()) out.add(m.group());
        return out;
    }

    /** The part of the invoice a failure is about: the reported place, widened by one level for each ".." in the test. */
    static String scope(String address, String test) {
        String scope = InvoiceDoc.elementOf(address);
        int ups = test == null ? 0 : test.split("\\.\\./", -1).length - 1;
        for (int i = 0; i < Math.min(ups, 2) && scope.lastIndexOf('/') > 0; i++) scope = scope.substring(0, scope.lastIndexOf('/'));
        return scope;
    }

    static boolean concerns(String path, String address, String test) {
        if (path.equals(address) || InvoiceDoc.elementOf(path).equals(address)) return true;
        String scope = scope(address, test);
        if (!path.startsWith(scope + "/")) return false;
        String last = path.substring(path.lastIndexOf('/') + 1).replaceAll("\\[\\d+]", "");
        String element = InvoiceDoc.elementOf(path);
        String lastElement = element.substring(element.lastIndexOf('/') + 1).replaceAll("\\[\\d+]", "");
        Set<String> names = names(test);
        return names.contains(last) || names.contains(lastElement) && !path.contains("/@");
    }

    /** Mapped fields that a failure in this report is about. */
    private List<Evidence.Mapped> relevant(Report report, String docType) {
        List<Evidence.Mapped> out = new ArrayList<>();
        for (Finding f : report.findings()) {
            if (!f.fatal()) continue;
            String address = Locations.address(f.location());
            if (address == null) continue;
            for (Evidence.Mapped m : ev.mapped(docType)) {
                if (concerns(m.path(), address, f.test()) && !out.contains(m)) out.add(m);
            }
        }
        return out;
    }

    private Set<String> implicated(Report report, String docType) {
        Set<String> out = new LinkedHashSet<>();
        for (Evidence.Mapped m : relevant(report, docType)) out.add(m.path());
        return out;
    }

    /** Places where a rule's fixed value could go: existing values the test names, and named children that are absent. */
    private static List<String> targets(InvoiceDoc doc, String address, String test) {
        List<String> out = new ArrayList<>();
        Map<String, String> leaves = doc.leaves();
        if (leaves.containsKey(address)) out.add(address);
        for (String path : leaves.keySet()) {
            if (!out.contains(path) && concerns(path, address, test)) out.add(path);
        }
        if (!address.contains("/@")) {
            for (String name : names(test)) {
                String path = name.startsWith("@") ? address + "/" + name : address + "/" + name + "[1]";
                if (name.startsWith("cbc:") && !doc.exists(path) && !out.contains(path)) out.add(path);
                if (name.startsWith("@") && leaves.containsKey(address) && !doc.exists(path) && !out.contains(path)) out.add(path);
            }
        }
        return out.size() > 12 ? out.subList(0, 12) : out;
    }

    /** For each failure that is left: which mapped fields it is about and what the tenant's data says about them. */
    private List<Open> open(Checker.Result r, String docType) {
        List<Open> out = new ArrayList<>();
        for (Finding f : r.report().findings()) {
            if (!f.fatal()) continue;
            String address = Locations.address(f.location());
            List<String> fields = new ArrayList<>();
            StringBuilder note = new StringBuilder();
            if (address != null) {
                for (Evidence.Mapped m : ev.mapped(docType)) {
                    if (!concerns(m.path(), address, f.test())) continue;
                    fields.add(m.path());
                    if (m.ref() == null) continue;
                    if (m.error() != null) note.append(m.path()).append(": ").append(m.ref()).append('.').append(m.field())
                            .append(" cannot be read by the mapping (").append(m.error()).append("). ");
                    else if (m.value() == null || m.value().isBlank()) note.append(m.path()).append(": ").append(m.ref()).append('.')
                            .append(m.field()).append(" is empty in the tenant's records. ");
                    else if (Values.same(m.value(), r.doc().get(m.path()))) {
                        OffMap.Found found = checker.offMap(r.doc(), m.path());
                        note.append(m.path()).append(": the invoice already holds the record's value '").append(m.value())
                                .append("' (").append(m.ref()).append('.').append(m.field()).append("). ");
                        if (found.value() == null && found.why() != null) note.append(found.why()).append(' ');
                    }
                }
            }
            if (address != null) {
                // The first field is the one a person is asked about: prefer the reported place itself over the
                // wider part of the invoice the test reaches into, and a value that is missing over one that is there.
                String here = InvoiceDoc.elementOf(address);
                fields.sort(Comparator.comparingInt((String p) -> (p.startsWith(here + "/") || p.equals(address) ? 0 : 2)
                        + (r.doc().get(p) == null ? 0 : 1)));
            }
            out.add(new Open(f.ruleId(), address, f.text(), fields, note.toString().strip()));
        }
        return out;
    }
}
