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

    /** Each round can open the way for the next: a value that is now there has neighbours that go with it. */
    private static final int ROUNDS = 5;

    /** The state of one search: what has been accepted so far, and what was refused and is not proposed again. */
    private final class Search {
        final InvoiceDoc original;
        List<Op> ops;
        Checker.Result r;
        final Set<String> refused = new LinkedHashSet<>();

        Search(InvoiceDoc original, List<Op> given) {
            this.original = original;
            r = checker.check(original, given);
            ops = kept(r);
        }

        boolean passes() { return r.report().passes(); }

        boolean open(Op op) { return !taken(ops, op.path()) && !refused.contains(op.op() + " " + op.path() + " " + op.value()); }

        /** Puts proposals to the checker. True when it kept at least one. */
        boolean propose(List<Op> more) {
            more = more.stream().filter(this::open).toList();
            if (more.isEmpty()) return false;
            List<Op> all = new ArrayList<>(ops);
            all.addAll(more);
            Checker.Result tried = checker.check(original, all);
            List<Op> now = kept(tried);
            boolean any = false, lost = false;
            for (Op op : more) {
                if (now.contains(op)) any = true;
                else lost = refused.add(op.op() + " " + op.path() + " " + op.value());
            }
            if (!any) return false;
            // What the search tried and the checker refused is not part of the answer.
            r = lost ? checker.check(original, now) : tried;
            ops = kept(r);
            return true;
        }
    }

    public Result run(InvoiceDoc original, List<Op> given) {
        String docType = original.docType();
        Search s = new Search(original, new ArrayList<>(given));
        Map<String, String> mapping = new LinkedHashMap<>();
        for (int sweep = 0; search && sweep < 2 && !s.passes(); sweep++) {
            for (int round = 0; round < ROUNDS && !s.passes(); round++) {
                boolean moved = s.propose(drift(s, docType));
                if (!s.passes()) moved |= s.propose(offMap(s, docType, mapping));
                if (!s.passes()) moved |= s.propose(required(s, docType));
                if (!s.passes()) moved |= s.propose(ruleValues(s, docType));
                if (!moved) break;
            }
            // The amounts the invoice's own calculation decides, worked out together from its inputs once the
            // inputs are settled.
            if (s.passes() || !s.propose(Arithmetic.derive(ev, original, s.r.doc(), s.ops, checker,
                    s.r.report().findings().stream().filter(Finding::fatal).toList()))) break;
        }
        // The rules stop complaining as soon as the one value they test is right. The rest of the same small group
        // (the street and city beside a corrected emirate) comes from the same record and is no less wrong. This
        // is not part of the search: it holds whoever proposed the correction. So does the tax breakdown, which
        // says again what the corrected line says about its category.
        for (int pass = 0; pass < 2 && s.passes() && !s.ops.isEmpty(); pass++) {
            boolean moved = s.propose(drift(s, docType));
            if (s.passes()) moved |= s.propose(Arithmetic.restated(ev, original, s.r.doc(), s.ops));
            if (!moved) break;
        }
        List<Open> open = open(s.r, docType);
        List<String> asked = !search ? List.of() : open.stream().filter(o -> !o.fields().isEmpty()).map(o -> o.fields().get(0)).toList();
        return new Result(s.r, s.ops, open, causes(ev, docType, s.r, mapping, asked));
    }

    /** Where the invoice differs from what the tenant's own data says. */
    private List<Op> drift(Search s, String docType) {
        List<Op> out = new ArrayList<>();
        Set<String> blamed = implicated(s.r.doc(), s.r.report(), docType);
        InvoiceDoc doc = s.r.doc();
        for (Evidence.Mapped m : ev.mapped(docType)) {
            if (m.error() != null || taken(s.ops, m.path())) continue;
            boolean named = allDrift || blamed.contains(m.path());
            // A value that was just proved brings the rest of its small group with it: the attributes that say
            // what kind of number it is, the code beside it.
            if (!named && !near(m.path(), s.ops)) continue;
            String now = doc.get(m.path());
            Proof proof = Proof.record(m.ref() == null ? "field_map" : m.ref(), m.field(), m.entry().via());
            if (m.value() == null || m.value().isBlank()) {
                if (now != null && named) out.add(Op.remove(m.path(), Proof.unbacked()));
            } else if (m.path().contains("/@") && blank(doc.get(InvoiceDoc.elementOf(m.path())))) {
                // An attribute describes a value. Without the value there is nothing to describe.
            } else if (now == null) {
                out.add(Op.add(m.path(), m.value(), proof));
            } else if (!Values.same(now, m.value())) {
                out.add(Op.set(m.path(), m.value(), proof));
            }
        }
        return out;
    }

    private static boolean blank(String s) { return s == null || s.isBlank(); }

    /** True when the path is an attribute of a changed value, or sits in the same small group as one. */
    static boolean near(String path, List<Op> ops) {
        String element = InvoiceDoc.elementOf(path);
        for (Op op : ops) {
            if (op.op().equals("remove")) continue;
            String changed = InvoiceDoc.elementOf(op.path());
            if (element.equals(changed)) return true;
            String group = changed.substring(0, changed.lastIndexOf('/'));
            // The invoice itself and a whole line are not small groups.
            if (group.chars().filter(c -> c == '/').count() >= 2 && !group.matches(".*/cac:(Invoice|CreditNote)Line\\[\\d+]") && path.startsWith(group + "/")) return true;
        }
        return false;
    }

    /** The mapped value is in the invoice and is rejected: is there exactly one other reading of the same record? */
    private List<Op> offMap(Search s, String docType, Map<String, String> mapping) {
        List<Op> out = new ArrayList<>();
        for (Evidence.Mapped m : relevant(s.r.doc(), s.r.report(), docType)) {
            if (m.ref() == null || taken(s.ops, m.path())) continue;
            OffMap.Found found = checker.offMap(s.r.doc(), m.path());
            if (found.value() == null) continue;
            Proof proof = Proof.record(m.ref(), found.field(), found.via());
            out.add(s.r.doc().exists(m.path()) ? Op.set(m.path(), found.value(), proof) : Op.add(m.path(), found.value(), proof));
            mapping.put(m.path(), m.entry().path());
        }
        return out;
    }

    private static final Pattern INCOMPLETE = Pattern.compile("The content of element '([^']+)' is not complete\\. One of '\\{([^}]*)}' is expected");

    /**
     * The format says a group is incomplete. A missing piece is filled only when a rule decides its value: a
     * meaningless value there makes the rule fail, and exactly one value the rule names makes it pass.
     */
    private List<Op> required(Search s, String docType) {
        List<Op> out = new ArrayList<>();
        InvoiceDoc doc = s.r.doc();
        Set<String> before = Checker.fatal(s.r.report());
        List<String> elements = doc.elements();
        for (Finding f : s.r.report().findings()) {
            if (!f.fatal() || !f.ruleId().equals("SP-XSD")) continue;
            Matcher m = INCOMPLETE.matcher(f.text());
            if (!m.find()) continue;
            String parent = m.group(1);
            List<String> wanted = new ArrayList<>();
            for (String q : m.group(2).split(",\\s*")) {
                String name = q.substring(q.lastIndexOf(':') + 1).strip();
                wanted.add((q.contains("CommonAggregateComponents") ? "cac:" : "cbc:") + name);
            }
            List<Op> hits = new ArrayList<>();
            int tried = 0;
            for (String at : elements) {
                if (!InvoiceDoc.generic(at).endsWith("/" + parent)) continue;
                for (String child : wanted) {
                    for (String path : leavesOf(doc, elements, at, parent, child)) {
                        if (doc.exists(path) || taken(s.ops, path) || tried++ > 12) continue;
                        Evidence.Mapped mapped = mapped(path, docType);
                        if (mapped != null && mapped.ref() != null) continue;
                        for (Finding fired : checker.probe(doc, path, before)) {
                            for (String lit : Checker.literals(fired.test())) {
                                Op op = Op.add(path, lit, Proof.rule(fired.ruleId()));
                                if (hits.stream().noneMatch(h -> h.path().equals(path) && Values.same(h.value(), lit))
                                        && checker.improves(doc, op, lit, before)) hits.add(op);
                            }
                        }
                    }
                }
            }
            if (hits.size() == 1) out.add(hits.get(0));
        }
        return out.isEmpty() ? together(s, docType) : out;
    }

    private static final Pattern MISPLACED = Pattern.compile(
            "Invalid content was found starting with element '\\{\"[^\"]+\":(\\w+)}'\\. One of '\\{([^}]*)}' is expected");
    private static final Pattern BASIC = Pattern.compile("cbc:([A-Za-z]+)");
    /** No more than this many values are looked for as one set, and no more than this many sets are tried. */
    private static final int TIED = 3, SETS = 64;

    /**
     * Values the format ties together: none can be written alone without breaking the format, so they are looked
     * for as one set. Every missing piece first gets a meaningless value. The rules that then fail name the
     * candidates: the values they quote and the values of the fields they compare with. The one set that settles
     * the most is proposed, and the checker still has to prove each value of it on its own.
     */
    private List<Op> together(Search s, String docType) {
        InvoiceDoc trial = s.r.doc();
        Report report = s.r.report();
        List<String> paths = new ArrayList<>();
        while (Checker.malformed(report)) {
            String path = paths.size() < TIED ? missing(trial, report) : null;
            if (path == null || taken(s.ops, path)) return List.of();
            Evidence.Mapped mapped = mapped(path, docType);
            if (mapped != null && mapped.ref() != null) return List.of();
            trial = checker.trial(trial, path, Checker.DECOY);
            if (trial == null) return List.of();
            paths.add(path);
            report = checker.validate(trial);
        }
        if (paths.isEmpty()) return List.of();
        Set<String> before = Checker.fatal(report);
        List<List<String>> candidates = new ArrayList<>();
        int sets = 1;
        for (String path : paths) {
            String name = path.substring(path.lastIndexOf('/') + 1).replaceAll("\\[\\d+]", "");
            List<String> values = new ArrayList<>();
            for (Finding f : report.findings()) {
                if (!f.fatal() || f.test() == null || !concerns(f, path, name)) continue;
                for (String lit : Checker.literals(f.test())) if (!values.contains(lit)) values.add(lit);
                Set<String> named = new LinkedHashSet<>();
                Matcher m = BASIC.matcher(f.test());
                while (m.find()) named.add("/cbc:" + m.group(1));
                for (Map.Entry<String, String> leaf : trial.leaves().entrySet()) {
                    String at = leaf.getKey(), value = leaf.getValue() == null ? "" : leaf.getValue().strip();
                    if (paths.contains(at) || at.contains("/@") || value.isEmpty() || values.contains(value)) continue;
                    if (named.stream().anyMatch(InvoiceDoc.generic(at)::endsWith)) values.add(value);
                }
            }
            if (values.isEmpty() || (sets *= values.size()) > SETS) return List.of();
            candidates.add(values);
        }
        List<String> best = null;
        Set<String> left = null;
        boolean alone = false;
        for (int n = 0; n < sets; n++) {
            InvoiceDoc with = trial;
            List<String> set = new ArrayList<>();
            for (int i = 0, k = n; i < paths.size() && with != null; k /= candidates.get(i).size(), i++) {
                set.add(candidates.get(i).get(k % candidates.get(i).size()));
                with = checker.trial(with, paths.get(i), set.get(i));
            }
            if (with == null) continue;
            Set<String> after = Checker.fatal(checker.validate(with));
            if (!before.containsAll(after) || after.size() >= before.size()) continue;
            if (left == null || after.size() < left.size()) {
                best = set;
                left = after;
                alone = true;
            } else if (after.size() == left.size()) {
                alone = false;
            }
        }
        if (best == null || !alone) return List.of();
        List<Op> out = new ArrayList<>();
        for (int i = 0; i < paths.size(); i++) {
            String at = paths.get(i), name = at.substring(at.lastIndexOf('/') + 1).replaceAll("\\[\\d+]", "");
            Set<String> gone = left;
            Finding rule = report.findings().stream()
                    .filter(f -> f.fatal() && f.test() != null && concerns(f, at, name) && gone.stream().noneMatch(k -> k.startsWith(f.ruleId() + "@")))
                    .findFirst().orElse(null);
            if (rule == null) return List.of();
            out.add(Op.add(paths.get(i), best.get(i), Proof.rule(rule.ruleId())));
        }
        return out;
    }

    /** A rule concerns a value when it fails on that very value or its test names the kind of field. */
    private static boolean concerns(Finding f, String path, String name) {
        return f.test().contains(name) || path.equals(Locations.address(f.location()));
    }

    /** The plain value the format says is missing, read from its own message; null when it does not name one. */
    private static String missing(InvoiceDoc doc, Report report) {
        for (Finding f : report.findings()) {
            if (!f.fatal() || !f.ruleId().equals("SP-XSD")) continue;
            Matcher incomplete = INCOMPLETE.matcher(f.text()), misplaced = MISPLACED.matcher(f.text());
            String wanted;
            List<String> parents = new ArrayList<>();
            if (incomplete.find()) {
                wanted = incomplete.group(2);
                for (String at : doc.elements()) if (InvoiceDoc.generic(at).endsWith("/" + incomplete.group(1))) parents.add(at);
            } else if (misplaced.find()) {
                wanted = misplaced.group(2);
                for (String at : doc.elements()) {
                    String g = InvoiceDoc.generic(at);
                    if (g.substring(g.lastIndexOf(':') + 1).equals(misplaced.group(1))) parents.add(at.substring(0, at.lastIndexOf('/')));
                }
            } else {
                continue;
            }
            // The message lists what may come next in order; the last one is the one that has to.
            String last = wanted.substring(wanted.lastIndexOf(',') + 1).strip();
            String name = last.substring(last.lastIndexOf(':') + 1);
            for (String parent : parents) {
                if (last.contains("CommonBasicComponents")) {
                    if (!doc.exists(parent + "/cbc:" + name + "[1]")) return parent + "/cbc:" + name + "[1]";
                    continue;
                }
                // A missing group holds its value where the same group holds it elsewhere in this invoice (the
                // seller's tax scheme, for the buyer's). Only a group with one value can be named this way.
                String step = parent.substring(parent.lastIndexOf('/') + 1).replaceAll("\\[\\d+]", "");
                List<String> leaves = leavesOf(doc, doc.elements(), parent, step, "cac:" + name);
                if (leaves.size() == 1 && !doc.exists(leaves.get(0))) return leaves.get(0);
            }
        }
        return null;
    }

    /**
     * Where a missing child could hold a value: the child itself when it is a plain value, otherwise the same
     * places that are filled in another group of the same kind in this invoice (the seller's, for the buyer's).
     */
    private static List<String> leavesOf(InvoiceDoc doc, List<String> elements, String at, String parent, String child) {
        if (child.startsWith("cbc:")) return List.of(at + "/" + child + "[1]");
        List<String> out = new ArrayList<>();
        String tail = "/" + parent + "/" + child;
        for (String leaf : doc.leaves().keySet()) {
            if (leaf.contains("/@")) continue;
            String g = InvoiceDoc.generic(leaf);
            int i = g.indexOf(tail + "/");
            if (i < 0) continue;
            String rest = leaf.substring(indexAfter(leaf, InvoiceDoc.generic(leaf), i + tail.length()));
            String path = at + "/" + child + "[1]" + rest;
            if (!out.contains(path)) out.add(path);
        }
        return out;
    }

    /** The position in an indexed path that matches a position in the same path without its indexes. */
    private static int indexAfter(String indexed, String generic, int genericPos) {
        int i = 0, g = 0;
        while (g < genericPos && i < indexed.length()) {
            if (indexed.charAt(i) == '[') {
                while (indexed.charAt(i) != ']') i++;
                i++;
                continue;
            }
            i++;
            g++;
        }
        while (i < indexed.length() && indexed.charAt(i) == '[') i = indexed.indexOf(']', i) + 1;
        return i;
    }

    /** A rule that names the only value it accepts. */
    private List<Op> ruleValues(Search s, String docType) {
        List<Op> out = new ArrayList<>();
        InvoiceDoc doc = s.r.doc();
        Set<String> before = Checker.fatal(s.r.report());
        for (Finding f : s.r.report().findings()) {
            if (!f.fatal()) continue;
            String address = Locations.address(f.location());
            if (address == null) continue;
            Set<String> literals = Checker.literals(f.test());
            if (literals.size() > 200) continue;
            // A long code list is only tried on the value the rule sits on and its attributes.
            boolean longList = literals.size() > 40;
            List<Op> hits = new ArrayList<>();
            for (String path : targets(doc, address, f.test())) {
                if (longList && !path.equals(address) && !path.startsWith(address + "/@")) continue;
                if (taken(s.ops, path) || mapped(path, docType) != null && mapped(path, docType).ref() != null) continue;
                if (doc.exists(path) && !checker.constrains(doc, path, f.ruleId())) continue;
                for (String lit : literals) {
                    Op op = doc.exists(path) ? Op.set(path, lit, Proof.rule(f.ruleId())) : Op.add(path, lit, Proof.rule(f.ruleId()));
                    if (checker.settles(doc, path, lit, before)) hits.add(op);
                }
            }
            if (hits.isEmpty()) {
                // No value the rule names works. Try the slips of one keystroke on the short values it is about.
                for (String path : targets(doc, address, f.test())) {
                    if (!doc.exists(path) || taken(s.ops, path) || mapped(path, docType) != null && mapped(path, docType).ref() != null) continue;
                    if (!Checker.aboutOnly(f.test(), path) || !checker.constrains(doc, path, f.ruleId())) continue;
                    for (String c : Checker.oneKeystroke(doc.get(path))) {
                        if (checker.settles(doc, path, c, before)) hits.add(Op.set(path, c, Proof.rule(f.ruleId())));
                    }
                }
                if (hits.size() > 1) continue;
            }
            Op hit = hits.size() == 1 ? hits.get(0) : closest(doc, hits);
            if (hit != null && out.stream().noneMatch(o -> o.path().equals(hit.path()))) out.add(hit);
        }
        return out;
    }

    /** Several allowed values for one field that already holds something: the one closest to what it holds. */
    private static Op closest(InvoiceDoc doc, List<Op> hits) {
        if (hits.isEmpty() || hits.stream().anyMatch(h -> !h.path().equals(hits.get(0).path()))) return null;
        String near = Checker.nearest(doc.get(hits.get(0).path()), hits.stream().map(Op::value).toList());
        return hits.stream().filter(h -> h.value().equals(near)).findFirst().orElse(null);
    }

    /**
     * Why the invoice was wrong, as far as the changes and the questions show: a mapping entry that reads the
     * wrong field, or a record field that is empty or wrong. Keyed by invoice path, value {@code kind|ref}.
     */
    static Map<String, String> causes(Evidence ev, String docType, Checker.Result r, Map<String, String> mapping, List<String> asked) {
        Map<String, String> out = new LinkedHashMap<>();
        for (Checker.Verdict v : r.accepted()) {
            if (mapping.containsKey(v.op().path()) && v.strength() != null && v.strength().startsWith("record_offmap")) {
                out.put(v.op().path(), "mapping|" + mapping.get(v.op().path()));
            }
        }
        List<String> paths = new ArrayList<>();
        for (Checker.Verdict v : r.accepted()) {
            String kind = v.op().proof().kind();
            if (List.of("record", "human", "document").contains(kind) && !v.op().path().contains("/@")) paths.add(v.op().path());
        }
        paths.addAll(asked);
        for (String path : paths) {
            if (out.containsKey(path)) continue;
            Evidence.Mapped m = ev.mapped(docType).stream().filter(x -> x.path().equals(path)).findFirst().orElse(null);
            if (m == null || m.ref() == null) continue;
            out.put(path, "source_record|" + m.ref() + ":" + oneBased(m.field()));
        }
        return out;
    }

    private static final Pattern INDEX = Pattern.compile("\\[(\\d+)]");

    /** Record fields count array elements from zero; a person reading the cause counts from one. */
    static String oneBased(String field) {
        return INDEX.matcher(field).replaceAll(x -> "[" + (Integer.parseInt(x.group(1)) + 1) + "]");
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

    private static final Pattern UPWARD = Pattern.compile("((?:\\.\\./)+)((?:c[ab]c:\\w+/)*c[ab]c:\\w+)");

    /**
     * A rule reported at one place can point at a field somewhere else by walking up and across ("the buyer's tax
     * number", seen from an invoice line). Following that walk gives the field the rule is really about.
     */
    static boolean pointed(String path, String address, String test) {
        if (test == null) return false;
        Matcher m = UPWARD.matcher(test);
        while (m.find()) {
            String at = InvoiceDoc.elementOf(address);
            int ups = m.group(1).length() / 3;
            for (int i = 0; i < ups && at.lastIndexOf('/') > 0; i++) at = at.substring(0, at.lastIndexOf('/'));
            String target = InvoiceDoc.generic(at + "/" + m.group(2)), generic = InvoiceDoc.generic(path);
            if (generic.equals(target) || generic.startsWith(target + "/")) return true;
        }
        return false;
    }

    static boolean concerns(String path, String address, String test) {
        if (path.equals(address) || InvoiceDoc.elementOf(path).equals(address)) return true;
        if (pointed(path, address, test)) return true;
        String scope = scope(address, test);
        if (!path.startsWith(scope + "/")) return false;
        String last = path.substring(path.lastIndexOf('/') + 1).replaceAll("\\[\\d+]", "");
        String element = InvoiceDoc.elementOf(path);
        String lastElement = element.substring(element.lastIndexOf('/') + 1).replaceAll("\\[\\d+]", "");
        Set<String> names = names(test);
        return names.contains(last) || names.contains(lastElement) && !path.contains("/@");
    }

    /**
     * A rule that names a block the invoice does not have at all (a credit note with no reference to the invoice
     * it corrects) is about every field of that block, whatever the fields are called.
     */
    static boolean wants(InvoiceDoc doc, String path, String address, String test) {
        String scope = scope(address, test);
        if (!path.startsWith(scope + "/cac:")) return false;
        Set<String> names = names(test), leaves = doc.leaves().keySet();
        for (int end = path.indexOf('/', scope.length() + 1); end > 0; end = path.indexOf('/', end + 1)) {
            String block = path.substring(0, end);
            String step = InvoiceDoc.generic(block.substring(block.lastIndexOf('/') + 1));
            if (!step.startsWith("cac:") || !names.contains(step)) return false;
            if (leaves.stream().noneMatch(l -> l.startsWith(block + "/"))) return true;
        }
        return false;
    }

    /** Mapped fields that a failure in this report is about. */
    private List<Evidence.Mapped> relevant(InvoiceDoc doc, Report report, String docType) {
        List<Evidence.Mapped> out = new ArrayList<>();
        for (Finding f : report.findings()) {
            if (!f.fatal()) continue;
            String address = Locations.address(f.location());
            if (address == null) continue;
            for (Evidence.Mapped m : ev.mapped(docType)) {
                if ((concerns(m.path(), address, f.test()) || wants(doc, m.path(), address, f.test())) && !out.contains(m)) out.add(m);
            }
        }
        return out;
    }

    private Set<String> implicated(InvoiceDoc doc, Report report, String docType) {
        Set<String> out = new LinkedHashSet<>();
        for (Evidence.Mapped m : relevant(doc, report, docType)) out.add(m.path());
        return out;
    }

    /**
     * Fields of a block that a change started and did not finish. When a correction adds a block the invoice did
     * not have, every field the company's mapping puts in that block belongs to the correction: half a reference
     * passes the official check and is still not the truth.
     */
    public static List<String> unfinished(Evidence ev, InvoiceDoc original, InvoiceDoc doc, List<Op> ops) {
        List<String> out = new ArrayList<>();
        for (Op op : ops) {
            String block = block(original, op);
            if (block == null) continue;
            for (Evidence.Mapped m : ev.mapped(doc.docType())) {
                if (m.path().startsWith(block + "/") && !m.path().contains("/@") && !doc.exists(m.path()) && !out.contains(m.path())) out.add(m.path());
            }
        }
        return out;
    }

    /** The block an added value starts: the outermost element above it that the original invoice had nothing under. Null when there is none. */
    public static String block(InvoiceDoc original, Op op) {
        if (!op.op().equals("add")) return null;
        Set<String> had = original.leaves().keySet();
        String element = InvoiceDoc.elementOf(op.path());
        for (int i = element.indexOf('/', 1); i > 0; i = element.indexOf('/', i + 1)) {
            String prefix = element.substring(0, i);
            if (prefix.lastIndexOf('/') > 0 && had.stream().noneMatch(l -> l.startsWith(prefix + "/"))) return prefix;
        }
        return null;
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
                    if (!concerns(m.path(), address, f.test()) && !wants(r.doc(), m.path(), address, f.test())) continue;
                    fields.add(m.path());
                    if (m.ref() == null) continue;
                    if (m.rivals() != null) note.append(m.path()).append(": ").append(m.error()).append(' ');
                    else if (m.error() != null) note.append(m.path()).append(": ").append(m.ref()).append('.').append(m.field())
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
                // The first field is the one a person is asked about: a field the test walks to comes first, then the
                // reported place itself over the wider part of the invoice, and a value that is missing over one that is there.
                String here = InvoiceDoc.elementOf(address);
                fields.sort(Comparator.comparingInt((String p) -> (pointed(p, address, f.test()) ? -2
                        : p.startsWith(here + "/") || p.equals(address) ? 0 : 2) + (r.doc().get(p) == null ? 0 : 1)));
            }
            out.add(new Open(f.ruleId(), address, f.text(), fields, note.toString().strip()));
        }
        return out;
    }
}
