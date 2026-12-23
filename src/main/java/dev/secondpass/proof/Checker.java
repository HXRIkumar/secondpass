package dev.secondpass.proof;

import dev.secondpass.doc.InvoiceDoc;
import dev.secondpass.rules.Finding;
import dev.secondpass.rules.Report;
import dev.secondpass.rules.Validator;
import dev.secondpass.tenant.Connector;
import dev.secondpass.tenant.Evidence;
import dev.secondpass.tenant.Tenant;
import dev.secondpass.tenant.Transforms;

import java.math.BigDecimal;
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
 * The only way a corrected invoice comes into being. It takes the original and a list of proposed changes,
 * keeps the changes whose proof it can re-check itself, and builds the result from those alone. Whoever
 * proposed the changes (a program or a language model) never writes the invoice, so the difference between
 * the original and the result is always a list of proven changes. When in doubt it refuses.
 */
public final class Checker {
    /** A second, independent reading of a document. Returns the value it finds for the field, or null. */
    public interface Reader {
        String read(Tenant.Doc doc, String path, String subject);
    }

    public record Verdict(Op op, boolean accepted, String strength, String reason) {}

    public record Result(InvoiceDoc doc, Report report, List<Verdict> verdicts) {
        public List<Verdict> accepted() { return verdicts.stream().filter(Verdict::accepted).toList(); }
        public List<Verdict> rejected() { return verdicts.stream().filter(v -> !v.accepted()).toList(); }
    }

    private final Validator validator;
    private final String pack, version;
    private final Evidence ev;
    private final Map<String, String> answers;
    private final Reader reader;
    private final java.util.concurrent.atomic.AtomicInteger validations = new java.util.concurrent.atomic.AtomicInteger();

    public Checker(Validator validator, String pack, String version, Evidence ev, Map<String, String> answers, Reader reader) {
        this.validator = validator;
        this.pack = pack;
        this.version = version;
        this.ev = ev;
        this.answers = answers == null ? Map.of() : answers;
        this.reader = reader;
    }

    public int validations() { return validations.get(); }

    public Report validate(InvoiceDoc doc) {
        validations.incrementAndGet();
        return validator.validate(pack, version, doc);
    }

    public static Set<String> fatal(Report r) {
        Set<String> out = new LinkedHashSet<>();
        for (Finding f : r.findings()) if (f.fatal()) out.add(f.ruleId() + "@" + f.location());
        return out;
    }

    public Result check(InvoiceDoc original, List<Op> proposed) {
        Map<Op, Verdict> verdicts = new LinkedHashMap<>();
        List<Op> live = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (Op op : proposed) {
            String shape = shape(op);
            if (shape != null) verdicts.put(op, new Verdict(op, false, null, shape));
            else if (!seen.add(op.path())) verdicts.put(op, new Verdict(op, false, null, "A second change to the same field."));
            else live.add(op);
        }
        Map<Op, String> strength = new LinkedHashMap<>();
        while (true) {
            Built built = build(original, live);
            if (built.failed != null) {
                verdicts.put(built.failed, new Verdict(built.failed, false, null, built.error));
                live.remove(built.failed);
                continue;
            }
            Report report = validate(built.doc);
            Op bad = null;
            String why = null;
            strength.clear();
            for (Op op : live) {
                String[] out = verify(op, original, built.doc, report, live);
                if (out[0] != null) {
                    bad = op;
                    why = out[0];
                    break;
                }
                strength.put(op, out[1]);
            }
            if (bad == null) {
                for (Op op : live) verdicts.put(op, new Verdict(op, true, strength.get(op), null));
                List<Verdict> ordered = proposed.stream().map(verdicts::get).toList();
                return new Result(built.doc, report, ordered);
            }
            verdicts.put(bad, new Verdict(bad, false, null, why));
            live.remove(bad);
        }
    }

    private static String shape(Op op) {
        if (op == null || op.op() == null || op.path() == null || op.proof() == null || op.proof().kind() == null) return "Incomplete change.";
        if (!List.of("set", "add", "remove").contains(op.op())) return "Unknown operation " + op.op() + ".";
        if (!op.op().equals("remove") && (op.value() == null || op.value().isBlank())) return "No value given.";
        boolean unbacked = op.proof().kind().equals("unbacked");
        if (op.op().equals("remove") != unbacked) return "Only a removal can be justified by an empty source, and a removal by nothing else.";
        return null;
    }

    private record Built(InvoiceDoc doc, Op failed, String error) {}

    /** Applies changes to a copy of the original: values first, then additions, then removals from the end backwards. */
    private Built build(InvoiceDoc original, List<Op> ops) {
        InvoiceDoc doc = original.copy();
        List<Op> ordered = new ArrayList<>(ops);
        ordered.sort(Comparator.comparingInt((Op o) -> List.of("set", "add", "remove").indexOf(o.op()))
                .thenComparing(o -> o.op().equals("remove") ? o.path() : "", Comparator.reverseOrder()));
        for (Op op : ordered) {
            try {
                switch (op.op()) {
                    case "set" -> doc.set(op.path(), op.value().strip());
                    case "add" -> doc.add(op.path(), op.value().strip(), validator.schema(validator.pack(pack, version)));
                    default -> doc.remove(op.path());
                }
            } catch (RuntimeException e) {
                return new Built(null, op, "Could not be applied: " + e.getMessage());
            }
        }
        return new Built(doc, null, null);
    }

    private InvoiceDoc without(InvoiceDoc original, List<Op> live, Op op) {
        List<Op> rest = new ArrayList<>(live);
        rest.remove(op);
        Built b = build(original, rest);
        return b.doc;
    }

    /** Returns {reason for refusal, strength}. Exactly one of the two is null. */
    private String[] verify(Op op, InvoiceDoc original, InvoiceDoc doc, Report report, List<Op> live) {
        Proof p = op.proof();
        try {
            return switch (p.kind()) {
                case "record" -> record(op, original, doc, report, live);
                case "document" -> document(op);
                case "compute" -> compute(op, original, doc, report, live);
                case "rule" -> rule(op, original, doc, report, live);
                case "human" -> human(op);
                case "unbacked" -> unbacked(op, original, doc, report, live);
                default -> no("Unknown kind of proof: " + p.kind() + ".");
            };
        } catch (RuntimeException e) {
            return no("The proof could not be checked: " + e.getMessage());
        }
    }

    private static String[] no(String reason) { return new String[] {reason, null}; }

    private static String[] yes(String strength) { return new String[] {null, strength}; }

    private Evidence.Mapped mappedAt(String path, String docType) {
        return ev.mapped(docType).stream().filter(m -> m.path().equals(path)).findFirst().orElse(null);
    }

    private String[] record(Op op, InvoiceDoc original, InvoiceDoc doc, Report report, List<Op> live) {
        Proof p = op.proof();
        Evidence.Mapped m = mappedAt(op.path(), doc.docType());
        if (m == null) return no("The tenant's mapping does not feed this field from any record.");
        if (m.ref() != null && ev.records().get(p.source()) == null) return no("Record " + p.source() + " does not belong to this invoice.");
        if (m.ref() == null) {
            return Values.same(m.value(), op.value()) ? yes("mapping_constant") : no("The mapping fixes this field to " + m.value() + ".");
        }
        if (!m.ref().equals(p.source())) return no("The mapping feeds this field from " + m.ref() + ", not from " + p.source() + ".");
        if (m.error() == null && m.value() != null && Values.same(m.value(), op.value())) return yes("record");

        InvoiceDoc base = without(original, live, op);
        Set<String> before = fatal(validate(base));
        OffMap.Found found = OffMap.unique(ev, m, v -> improves(base, op, v, before));
        if (found.value() == null) return no(found.why());
        if (!Values.same(found.value(), op.value())) {
            return no("The only other value of " + m.ref() + " that passes is " + found.value() + " (" + found.field() + ").");
        }
        return yes("record_offmap:" + found.field() + ":" + found.via());
    }

    /** The one other reading of the tenant's own record that passes at this address, if there is exactly one. */
    public OffMap.Found offMap(InvoiceDoc base, String path) {
        Evidence.Mapped m = mappedAt(path, base.docType());
        if (m == null) return new OffMap.Found(null, null, null, "The mapping does not feed this field.");
        Set<String> before = fatal(validate(base));
        return OffMap.unique(ev, m, v -> improves(base, Op.set(path, v, null), v, before));
    }

    /** True when writing the value removes at least one failure and adds none. */
    public boolean improves(InvoiceDoc base, Op op, String value, Set<String> before) {
        Set<String> after = after(base, op.path(), value);
        return after != null && before.containsAll(after) && after.size() < before.size();
    }

    /** The failures left once one value is written on top of a document, or null when it cannot be written there. */
    public Set<String> after(InvoiceDoc base, String path, String value) {
        InvoiceDoc trial = trial(base, path, value);
        return trial == null ? null : fatal(validate(trial));
    }

    /** A copy of the document with one value written, or null when it cannot be written there. */
    public InvoiceDoc trial(InvoiceDoc base, String path, String value) {
        InvoiceDoc trial = base.copy();
        try {
            if (trial.exists(path)) trial.set(path, value);
            else trial.add(path, value, validator.schema(validator.pack(pack, version)));
        } catch (RuntimeException e) {
            return null;
        }
        return trial;
    }

    private String[] document(Op op) {
        Proof p = op.proof();
        Tenant.Doc d = ev.documents().get(p.source());
        if (d == null) return no("Document " + p.source() + " does not belong to this invoice.");
        Connector c = ev.connector();
        String authority = c.documentAuthority(d.type());
        if (authority == null) return no("Document type " + d.type() + " has no trust level.");
        if (Values.identity(op.path()) && authority.equals("correspondence")) {
            return no("A message is never enough to change a value that says who someone is.");
        }
        String docType = op.path().substring(1, op.path().indexOf('/', 1));
        Evidence.Mapped m = mappedAt(op.path(), docType);
        if (m == null || m.ref() == null) return no("No record feeds this field, so the document cannot be tied to the right party.");
        Evidence.Rec rec = ev.records().get(m.ref());
        boolean about = rec != null && d.about().entrySet().stream().anyMatch(a -> a.getValue().equals(rec.key())
                && (a.getKey().equals(rec.type()) || a.getKey().equals(c.recordTypes().get(rec.type()).key())));
        if (!about) return no("The document is not about " + m.ref() + ", which is where this field comes from.");
        if (p.quote() == null || p.span() == null) return no("No quote given.");
        String text = squash(d.text()), quote = squash(p.quote()), span = squash(p.span());
        if (quote.isEmpty() || !text.contains(quote)) return no("The quote is not in the document.");
        if (span.isEmpty() || !quote.contains(span)) return no("The value is not inside the quote.");
        String via = p.via() == null ? "identity" : p.via();
        if (!Transforms.known(via) || List.of("lookup", "const").contains(Transforms.name(via))) return no("Transform " + via + " is not allowed here.");
        String value = Transforms.apply(via, span, null);
        if (!Values.same(value, op.value())) return no("The quoted text gives " + value + ", not " + op.value() + ".");
        if (m.error() == null && m.value() != null && !m.value().isBlank() && !Values.same(m.value(), op.value())
                && c.rank(authority) >= c.rank(rec.authority())) {
            return no("The record says " + m.value() + " and this document is not more trusted than the record, so a person has to decide.");
        }
        if (reader != null) {
            String second = reader.read(d, op.path(), m.ref());
            String shaped = null;
            try {
                shaped = second == null ? null : Transforms.apply(via, second, null);
            } catch (RuntimeException ignored) {
                // compared as read
            }
            if (second == null || !(Values.same(second, op.value()) || Values.same(shaped, op.value()))) {
                return no("A second, independent reading of the document found " + (second == null ? "no value" : second) + ".");
            }
        }
        return yes("document:" + authority);
    }

    private static String squash(String s) {
        return s == null ? "" : s.replaceAll("\\s+", " ").strip();
    }

    private String[] compute(Op op, InvoiceDoc original, InvoiceDoc doc, Report report, List<Op> live) {
        BigDecimal target = Values.decimal(op.value());
        if (target == null) return no("Only numbers can be computed.");
        if (op.proof().expr() == null) return no("No formula given.");
        Map<String, String> leaves = new LinkedHashMap<>(doc.leaves());
        leaves.remove(op.path());
        Expr.Result r = Expr.eval(op.proof().expr(), leaves);
        if (r.refs().isEmpty()) return no("The formula does not use any value of the invoice.");
        if (r.value().compareTo(target) != 0) return no("The formula gives " + r.value().toPlainString() + ", not " + op.value() + ".");
        if (needed(op, original, doc, report, live)) return yes("compute");
        String why = kept(op, original, doc, report, live, r.refs());
        return why == null ? yes("compute_kept") : no(why);
    }

    /**
     * A value that no rule checks may still have to follow a proven change: the original invoice computed it by
     * exactly this formula, and the formula's inputs moved only through changes that stand on their own (a record,
     * a document, a rule, a person, or arithmetic a rule asks for). A value is never kept by another kept value,
     * so two of them cannot hold each other up. Returns the reason for refusal, or null.
     */
    private String kept(Op op, InvoiceDoc original, InvoiceDoc doc, Report report, List<Op> live, Set<String> refsNow) {
        String none = "No rule asks for this change.";
        if (!op.op().equals("set")) return none;
        Evidence.Mapped m = mappedAt(op.path(), doc.docType());
        if (m != null && m.ref() != null) return none;
        BigDecimal was = Values.decimal(original.get(op.path()));
        if (was == null) return none;
        Map<String, String> then = new LinkedHashMap<>(original.leaves());
        then.remove(op.path());
        Expr.Result before;
        try {
            before = Expr.eval(op.proof().expr(), then);
        } catch (IllegalArgumentException e) {
            return none + " The formula cannot be read on the original invoice.";
        }
        if (before.refs().size() < 2) return none;
        if (before.value().compareTo(was) != 0) return none + " The original invoice did not compute this value by that formula.";
        Set<String> refs = new LinkedHashSet<>(before.refs());
        refs.addAll(refsNow);
        Map<String, String> now = doc.leaves();
        boolean moved = false;
        for (String ref : refs) {
            String a = then.get(ref), b = now.get(ref);
            if (a == null || b == null) return none + " The formula reads " + ref + ", which is not in both invoices.";
            if (Values.same(a, b)) continue;
            moved = true;
            Op by = live.stream().filter(o -> o.path().equals(ref) && !o.op().equals("remove")).findFirst().orElse(null);
            if (by == null) return none;
            if (by.proof().kind().equals("compute") && !needed(by, original, doc, report, live)) {
                return none + " " + ref + " moved only by a change no rule asks for.";
            }
        }
        return moved ? null : none;
    }

    private boolean needed(Op op, InvoiceDoc original, InvoiceDoc doc, Report report, List<Op> live) {
        Set<String> before = fatal(validate(without(original, live, op)));
        Set<String> after = fatal(report);
        return before.stream().anyMatch(k -> !after.contains(k));
    }

    private static final Pattern LITERAL = Pattern.compile("'([^']*)'|\"([^\"]*)\"");

    /** The fixed values a rule's test mentions. A list written as one string counts item by item. */
    public static Set<String> literals(String test) {
        Set<String> out = new LinkedHashSet<>();
        if (test == null) return out;
        Matcher m = LITERAL.matcher(test);
        while (m.find()) {
            String lit = m.group(1) != null ? m.group(1) : m.group(2);
            if (lit.isBlank()) continue;
            out.add(lit.strip());
            for (String part : lit.strip().split("\\s+")) out.add(part);
        }
        return out;
    }

    private String[] rule(Op op, InvoiceDoc original, InvoiceDoc doc, Report report, List<Op> live) {
        String id = op.proof().rule();
        if (id == null) return no("No rule named.");
        InvoiceDoc base = without(original, live, op);
        Report beforeReport = validate(base);
        List<Finding> fired = beforeReport.findings().stream().filter(f -> f.fatal() && f.ruleId().equals(id)).toList();
        if (fired.isEmpty()) return no("Rule " + id + " does not fail on this invoice.");
        Set<String> before = fatal(beforeReport);
        Set<String> candidates = new LinkedHashSet<>();
        for (Finding f : fired) candidates.addAll(literals(f.test()));
        List<String> working = new ArrayList<>();
        for (String c : candidates) {
            if (working.stream().anyMatch(w -> Values.same(w, c))) continue;
            if (improves(base, op, c, before)) working.add(c);
        }
        if (working.size() != 1) {
            return no(working.isEmpty() ? "No value named by rule " + id + " makes it pass here."
                    : "Rule " + id + " allows " + working.size() + " values here (" + working + "), so the rule does not decide it.");
        }
        if (!Values.same(working.get(0), op.value())) return no("Rule " + id + " leaves only " + working.get(0) + ".");
        return yes("rule");
    }

    private String[] human(Op op) {
        String answer = answers.get(op.path());
        if (answer == null) return no("Nobody has answered a question about this field.");
        if (!Values.same(answer, op.value())) return no("The person answered " + answer.strip() + ".");
        return yes("human");
    }

    private String[] unbacked(Op op, InvoiceDoc original, InvoiceDoc doc, Report report, List<Op> live) {
        List<Evidence.Mapped> under = ev.mapped(doc.docType()).stream()
                .filter(m -> m.path().equals(op.path()) || m.path().startsWith(op.path() + "/")).toList();
        if (under.isEmpty()) return no("The mapping does not feed this field, so its absence cannot be proven.");
        for (Evidence.Mapped m : under) {
            if (m.error() != null || (m.value() != null && !m.value().isBlank())) {
                return no("The tenant's data has a value for " + m.path() + ".");
            }
        }
        Set<String> before = fatal(validate(without(original, live, op)));
        Set<String> after = fatal(report);
        if (after.stream().anyMatch(k -> !before.contains(k))) return no("Removing this only trades one failure for another.");
        if (after.containsAll(before)) return no("No rule asks for this removal.");
        return yes("unbacked");
    }
}
