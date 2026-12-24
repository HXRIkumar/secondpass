package dev.secondpass.proof;

import dev.secondpass.doc.InvoiceDoc;
import dev.secondpass.doc.Locations;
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

    /** Format errors all sit at the root, so their text is what tells one from another. */
    private static String key(Finding f) {
        return f.ruleId() + "@" + f.location() + (f.ruleId().equals("SP-XSD") ? "#" + f.text() : "");
    }

    public static Set<String> fatal(Report r) {
        Set<String> out = new LinkedHashSet<>();
        for (Finding f : r.findings()) if (f.fatal()) out.add(key(f));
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

    /**
     * The last word on a set of changes. Rules are only read on an invoice that fits the document format, so a
     * change that breaks the format makes every rule failure vanish at once and looks like a repair. A repair may
     * pass through such a state while it is being put together, one value at a time, but it may not end in one:
     * here the changes that break the format are taken out and the rest are checked again.
     */
    public Result settle(InvoiceDoc original, List<Op> proposed) {
        Result r = check(original, proposed);
        if (!malformed(r.report()) || malformed(validate(original))) return r;
        Map<Op, Verdict> verdicts = new LinkedHashMap<>();
        for (Verdict v : r.verdicts()) verdicts.put(v.op(), v);
        List<Op> live = new ArrayList<>(r.accepted().stream().map(Verdict::op).toList());
        while (malformed(r.report()) && !live.isEmpty()) {
            // Take out the one change whose absence leaves the fewest format errors; the latest one on a tie.
            Op worst = live.get(live.size() - 1);
            long fewest = Long.MAX_VALUE;
            for (int i = live.size() - 1; i >= 0 && fewest > 0; i--) {
                InvoiceDoc rest = without(original, live, live.get(i));
                long errors = rest == null ? Long.MAX_VALUE : formatErrors(validate(rest));
                if (errors < fewest) {
                    fewest = errors;
                    worst = live.get(i);
                }
            }
            live.remove(worst);
            verdicts.put(worst, new Verdict(worst, false, null, "With this change the invoice no longer fits the document format."));
            r = check(original, live);
            for (Verdict v : r.verdicts()) verdicts.put(v.op(), v);
            live = new ArrayList<>(r.accepted().stream().map(Verdict::op).toList());
        }
        return new Result(r.doc(), r.report(), proposed.stream().map(verdicts::get).toList());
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
                .thenComparing(o -> o.op().equals("add") && o.path().contains("/@"))
                .thenComparing(o -> o.op().equals("remove") ? o.path() : "", Comparator.reverseOrder()));
        for (Op op : ordered) {
            try {
                if (op.op().equals("add") && op.path().contains("/@") && !doc.exists(InvoiceDoc.elementOf(op.path()))) {
                    // Writing it would create the element empty: a label on a value nobody has given.
                    return new Built(null, op, "The value this attribute describes is not in the invoice.");
                }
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
        // What describes a value goes with it: the currency of an amount is not left behind when the amount is taken out.
        if (op.op().equals("add") && !op.path().contains("/@")) {
            rest.removeIf(o -> o.op().equals("add") && o.path().startsWith(op.path() + "/@"));
        }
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
                case "example" -> example(op, original, doc, report, live);
                case "breakdown" -> breakdown(op, doc, live);
                case "unbacked" -> unbacked(op, original, doc, report, live);
                default -> no("Unknown kind of proof: " + p.kind() + ".");
            };
        } catch (RuntimeException e) {
            return no("The proof could not be checked: " + e.getMessage());
        }
    }

    private static long formatErrors(Report r) {
        return r.findings().stream().filter(f -> f.fatal() && f.ruleId().equals("SP-XSD")).count();
    }

    public static boolean malformed(Report r) {
        return formatErrors(r) > 0;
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
        if (m.rivals() != null) return no(m.error() + " The record does not settle it; a person has to choose.");
        if (m.ref() != null && ev.records().get(p.source()) == null) return no("Record " + p.source() + " does not belong to this invoice.");
        if (m.ref() == null) {
            return Values.same(m.value(), op.value()) ? yes("mapping_constant") : no("The mapping fixes this field to " + m.value() + ".");
        }
        if (!m.ref().equals(p.source())) return no("The mapping feeds this field from " + m.ref() + ", not from " + p.source() + ".");
        if (m.error() == null && m.value() != null && Values.same(m.value(), op.value())) {
            String own = m.entry().via() == null ? "identity" : m.entry().via();
            if (p.field() != null && !p.field().equals(m.field()) || p.via() != null && !p.via().equals(own)) {
                // The value is right, but what is written down as its origin is what an auditor will read later.
                return no("The mapping reads this field from " + m.ref() + "." + m.field() + " through " + own + ", and the proof names "
                        + p.field() + " through " + (p.via() == null ? "identity" : p.via()) + ".");
            }
            String doubt = contested(m.ref(), m.value(), false);
            return doubt == null ? yes("record") : no(doubt);
        }

        InvoiceDoc base = without(original, live, op);
        Set<String> before = fatal(validate(base));
        OffMap.Found found = OffMap.unique(ev, m, v -> improves(base, op, v, before));
        if (found.value() == null) return no(found.why());
        if (!Values.same(found.value(), op.value())) {
            return no("The only other value of " + m.ref() + " that passes is " + found.value() + " (" + found.field() + ").");
        }
        String doubt = contested(m.ref(), found.value(), true);
        return doubt == null ? yes("record_offmap:" + found.field() + ":" + found.via()) : no(doubt);
    }

    /**
     * A record is the tenant's own belief, and an official paper outranks it. When a more trusted document about
     * the same party names the record's value and, beside it, another value of the same shape, the record may be
     * the one that is out of date. The record alone no longer proves the value; someone has to read the paper.
     * A value found in a field the mapping does not point at is held to more: the paper has only to name another
     * value of that shape and not this one.
     */
    private String contested(String ref, String found, boolean offMap) {
        Evidence.Rec rec = ev.records().get(ref);
        Connector c = ev.connector();
        if (rec == null || found == null || found.strip().length() < 5) return null;
        String value = found.strip(), shape = shape(value);
        for (Tenant.Doc d : ev.documents().values()) {
            String authority = c.documentAuthority(d.type());
            if (authority == null || c.rank(authority) >= c.rank(rec.authority())) continue;
            boolean about = d.about().entrySet().stream().anyMatch(a -> a.getValue().equals(rec.key())
                    && (a.getKey().equals(rec.type()) || a.getKey().equals(c.recordTypes().get(rec.type()).key())));
            if (!about) continue;
            List<String> tokens = java.util.Arrays.stream(d.text().split("\\s+")).map(t -> t.replaceAll("^[\\p{Punct}]+|[\\p{Punct}]+$", "")).toList();
            String other = tokens.stream().filter(t -> !t.equals(value) && shape(t).equals(shape)).findFirst().orElse(null);
            if (!tokens.contains(value)) {
                if (!offMap || other == null) continue;
                return "Document " + d.id() + " (" + d.type().replace('_', ' ') + ", more trusted than the record) names " + other
                        + " and not " + value + ", which was only found in a field the mapping does not point at.";
            }
            if (other != null) {
                return "Document " + d.id() + " (" + d.type().replace('_', ' ') + ", more trusted than the record) names " + value
                        + " and also " + other + ", so the record may be out of date and does not settle this on its own.";
            }
        }
        return null;
    }

    private static String shape(String s) {
        return s.replaceAll("[0-9]", "9").replaceAll("[A-Za-z]", "A");
    }

    /** The one other reading of the tenant's own record that passes at this address, if there is exactly one. */
    public OffMap.Found offMap(InvoiceDoc base, String path) {
        Evidence.Mapped m = mappedAt(path, base.docType());
        if (m == null) return new OffMap.Found(null, null, null, "The mapping does not feed this field.");
        Set<String> before = fatal(validate(base));
        return OffMap.unique(ev, m, v -> improves(base, Op.set(path, v, null), v, before));
    }

    /**
     * True when the rule still fails with a meaningless value written here. A rule that goes quiet instead only
     * uses this value to decide whether it applies, and "fixing" it is a way out of the rule, not a correction.
     */
    public boolean constrains(InvoiceDoc base, String path, String ruleId) {
        Set<String> after = after(base, path, DECOY);
        return after != null && after.stream().anyMatch(k -> k.startsWith(ruleId + "@"));
    }

    private static final Pattern NAMED = Pattern.compile("(?:c[ab]c:|@)([A-Za-z]+)");

    /** True when a rule's test looks at this one value and at nothing else in the invoice. */
    public static boolean aboutOnly(String test, String path) {
        if (test == null) return false;
        String leaf = path.substring(path.lastIndexOf('/') + 1).replaceAll("\\[\\d+]", "").replaceAll("^(c[ab]c:|@)", "");
        Matcher m = NAMED.matcher(test);
        while (m.find()) if (!m.group(1).equals(leaf)) return false;
        return true;
    }

    /** A value that means nothing. Rules that accept it say nothing about what belongs in its place. */
    public static final String DECOY = "X";

    /** The failures that appear when a meaningless value is written where there was none. */
    public List<Finding> probe(InvoiceDoc base, String path, Set<String> before) {
        InvoiceDoc trial = trial(base, path, DECOY);
        if (trial == null) return List.of();
        return validate(trial).findings().stream().filter(f -> f.fatal() && !before.contains(key(f))).toList();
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
        if (c.rank(authority) == Integer.MAX_VALUE) return no("Trust level " + authority + " is not in the company's order of trust.");
        if (authority.equals("correspondence")) {
            // A message is what someone outside says. However ordinary it reads, nothing here can tell a true one
            // from a planted one, so it can point a person at a value and never prove one.
            return no("A message is what someone outside the company says. It proves nothing by itself, so a person has to confirm the value.");
        }
        if (Values.lookalike(op.value())) {
            return no("The value uses digits other than 0-9, hidden characters, or letters of two alphabets in one word, so a person has to type it.");
        }
        String docType = op.path().substring(1, op.path().indexOf('/', 1));
        Evidence.Mapped m = mappedAt(op.path(), docType);
        if (m == null || m.ref() == null) return no("No record feeds this field, so the document cannot be tied to the right party.");
        Evidence.Rec rec = ev.records().get(m.ref());
        if (rec == null || ev.filedUnder(d, rec).isEmpty()) return no("The document is not about " + m.ref() + ", which is where this field comes from.");
        if (Values.identity(op.path()) && c.rank(authority) >= c.rank(rec.authority())) {
            // An order or a contract is written by the other side. On who someone is it counts for no more than their word.
            return no("Only a document more trusted than the company's own records can set a value that says who someone is.");
        }
        if (p.quote() == null || p.span() == null) return no("No quote given.");
        String text = squash(d.text()), quote = squash(p.quote()), span = squash(p.span());
        String stranger = stranger(op.path(), m, docType, d.text());
        if (stranger != null) return no(stranger);
        if (quote.isEmpty() || !text.contains(quote)) return no("The quote is not in the document.");
        if (span.isEmpty() || !whole(quote, span)) return no("The value is not inside the quote as a whole word or number.");
        if (reader == null) {
            String rival = rival(d.text(), span);
            if (rival != null && !labelled(d.text(), quote, span)) {
                return no("The document also names " + rival + ". Without a second reading, only a line of the document that gives this value"
                        + " under its own label shows which one is meant.");
            }
        }
        String via = p.via() == null ? "identity" : p.via();
        // A code table is the company's own way of writing this field. Its text goes through that table and no
        // other, wherever the text was read.
        String own = m.entry().via() == null ? "identity" : m.entry().via();
        boolean coded = Transforms.name(own).equals("lookup");
        if (coded && !via.equals(own)) {
            return no("The company's mapping writes this field through its code table (" + own + "); the document's words have to go through it too.");
        }
        if (!Transforms.known(via) || !coded && List.of("lookup", "const").contains(Transforms.name(via))) return no("Transform " + via + " is not allowed here.");
        String value;
        try {
            value = Transforms.apply(via, span, c.lookups());
        } catch (Transforms.Failed f) {
            return no(f.getMessage() + ".");
        }
        if (!Values.same(value, op.value())) return no("The quoted text gives " + value + ", not " + op.value() + ".");
        if (m.error() == null && m.value() != null && !m.value().isBlank() && !Values.same(m.value(), op.value())
                && c.rank(authority) >= c.rank(rec.authority())) {
            return no("The record says " + m.value() + " and this document is not more trusted than the record, so a person has to decide.");
        }
        if (reader != null) {
            String second = reader.read(d, op.path(), m.ref());
            String shaped = null;
            try {
                shaped = second == null ? null : Transforms.apply(via, second.strip(), c.lookups());
            } catch (RuntimeException ignored) {
                // compared as read
            }
            if (second == null || !(Values.same(second, op.value()) || Values.same(shaped, op.value()))) {
                return no("A second, independent reading of the document found " + (second == null ? "no value" : second) + ".");
            }
        }
        return yes("document:" + authority);
    }

    /**
     * Being filed under a customer does not make a paper that customer's: a sister company's licence lands in the
     * same folder. Where the record gives the party's name, the document has to carry that name; where the record
     * says who issued this very value (the attributes on the field), the document has to carry that too. Returns
     * the reason for refusal, or null.
     */
    private String stranger(String path, Evidence.Mapped m, String docType, String text) {
        String words = plain(text);
        int cut = path.indexOf("cac:Party[1]/");
        String party = cut < 0 ? null : path.substring(0, cut + "cac:Party[1]/".length());
        List<String> names = new ArrayList<>();
        for (Evidence.Mapped x : ev.mapped(docType)) {
            if (x.value() == null || x.value().isBlank() || !m.ref().equals(x.ref())) continue;
            if (x.path().startsWith(path + "/@") && !words.contains(plain(x.value()))) {
                return "The record ties this value to " + x.value() + ", which the document does not mention. It may be another party's paper.";
            }
            if (party != null && x.path().startsWith(party)
                    && (x.path().endsWith("cbc:RegistrationName[1]") || x.path().endsWith("cac:PartyName[1]/cbc:Name[1]"))) {
                names.add(x.value().strip());
            }
        }
        if (!names.isEmpty() && names.stream().noneMatch(n -> names(text, n))) {
            return "The document does not name " + names.get(0) + ", the party this field is about. It may be another party's paper.";
        }
        // Naming the party somewhere is not enough when the paper says in so many words whose it is.
        List<String> holders = holders(text);
        if (!names.isEmpty() && !holders.isEmpty() && holders.stream().noneMatch(h -> names.stream().anyMatch(n -> letters(n).equals(letters(h))))) {
            return "The document is made out to " + holders.get(0) + ", not to " + names.get(0) + ". It may be another party's paper.";
        }
        return null;
    }

    private static final java.util.regex.Pattern HOLDER =
            java.util.regex.Pattern.compile("(?i)^\\s*[\\p{L} ()/]{0,40}\\bname\\b[\\p{L} ()/]{0,20}\\s*[:\\-]\\s*(.+?)\\s*$");

    /** The names a document gives under a label of its own ("Legal name of entity: ..."). */
    private static List<String> holders(String text) {
        List<String> out = new ArrayList<>();
        for (String line : text.split("\\R")) {
            java.util.regex.Matcher m = HOLDER.matcher(line);
            if (m.matches()) out.add(m.group(1));
        }
        return out;
    }

    private static String letters(String s) {
        return s.toLowerCase(java.util.Locale.ROOT).replaceAll("[^\\p{L}\\p{Nd}]+", "");
    }

    /**
     * A value the formula names and does not use: "amount * 0 + anything" reads the invoice and says nothing about
     * it. The formula is tried away from the invoice's own numbers, where a zero amount or a rounding cannot hide
     * an honest dependence.
     */
    private static String idle(String expr, Map<String, String> leaves, Set<String> refs) {
        Map<String, String> away = new LinkedHashMap<>(leaves);
        int n = 0;
        for (String ref : refs) {
            if (Values.decimal(leaves.get(ref)) != null) away.put(ref, new BigDecimal("7.31").add(new BigDecimal("1.17").multiply(BigDecimal.valueOf(n++))).toPlainString());
        }
        try {
            BigDecimal at = Expr.eval(expr, away).value();
            for (String ref : refs) {
                if (Values.decimal(leaves.get(ref)) == null) continue;
                boolean still = true;
                for (String other : List.of("23.9", "101.43")) {
                    Map<String, String> moved = new LinkedHashMap<>(away);
                    moved.put(ref, other);
                    still &= Expr.eval(expr, moved).value().compareTo(at) == 0;
                }
                if (still) return ref;
            }
        } catch (RuntimeException e) {
            return null; // a formula that cannot be tried elsewhere is judged on the invoice alone
        }
        return null;
    }

    /** True when the value stands in the text between word boundaries: not cut out of a longer word or number. */
    private static boolean whole(String text, String value) {
        for (int at = text.indexOf(value); at >= 0; at = text.indexOf(value, at + 1)) {
            int end = at + value.length();
            boolean before = at == 0 || !Character.isLetterOrDigit(text.charAt(at - 1)) || !Character.isLetterOrDigit(value.charAt(0));
            boolean after = end == text.length() || !Character.isLetterOrDigit(text.charAt(end))
                    || !Character.isLetterOrDigit(value.charAt(value.length() - 1));
            if (before && after) return true;
        }
        return false;
    }

    /** Another number of the same shape in the document, when the value is one: the sign that a quote can pick the wrong one. */
    private static String rival(String text, String value) {
        if (!value.matches(".*\\d.*") || value.contains(" ")) return null;
        String shape = shape(value);
        for (String raw : text.split("\\s+")) {
            String t = raw.replaceAll("^[\\p{Punct}]+|[\\p{Punct}]+$", "");
            if (!t.equals(value) && shape(t).equals(shape)) return t;
        }
        return null;
    }

    /** True when the quote is one whole line of the document of the form "label: value". */
    private static boolean labelled(String text, String quote, String value) {
        for (String line : text.split("\\R")) {
            String l = squash(line);
            int colon = l.lastIndexOf(':', l.length() - value.length());
            if (l.equals(quote) && l.endsWith(value) && colon > 0 && l.substring(colon + 1).strip().equals(value)) return true;
        }
        return false;
    }

    /**
     * The name has to stand whole: at the end of a line, or closed by punctuation. "Noor Electronics FZ-LLC" does
     * not name "Noor Electronics".
     */
    private static boolean names(String text, String name) {
        String want = plain(name).stripLeading();
        for (String line : text.split("\\R")) {
            if (plain(line).endsWith(" " + want)) return true;
            String low = squash(line).toLowerCase(java.util.Locale.ROOT);
            int at = low.indexOf(squash(name).toLowerCase(java.util.Locale.ROOT));
            int end = at < 0 ? -1 : at + squash(name).length();
            if (at >= 0 && end < low.length() && ":;,)".indexOf(low.charAt(end)) >= 0) return true;
        }
        return false;
    }

    private static String plain(String s) {
        return " " + s.toLowerCase(java.util.Locale.ROOT).replaceAll("[^\\p{L}\\p{Nd}]+", " ").strip() + " ";
    }

    private static String squash(String s) {
        return s == null ? "" : s.replaceAll("\\s+", " ").strip();
    }

    private String[] compute(Op op, InvoiceDoc original, InvoiceDoc doc, Report report, List<Op> live) {
        BigDecimal target = Values.decimal(op.value());
        if (target == null) return no("Only numbers can be computed.");
        if (op.proof().expr() == null) return no("No formula given.");
        if (Values.identity(op.path())) return no("A value that says who someone is cannot be the result of arithmetic.");
        Map<String, String> leaves = new LinkedHashMap<>(doc.leaves());
        leaves.remove(op.path());
        Expr.Result r = Expr.eval(op.proof().expr(), leaves);
        if (r.refs().isEmpty()) return no("The formula does not use any value of the invoice.");
        String idle = idle(op.proof().expr(), leaves, r.refs());
        if (idle != null) return no("The result does not depend on " + idle + ", so the formula is a constant with an address written beside it.");
        if (r.value().compareTo(target) != 0) return no("The formula gives " + r.value().toPlainString() + ", not " + op.value() + ".");
        if (needed(op, original, doc, report, live)) {
            if (!op.op().equals("add") || weighed(op, target, doc, report)) return yes("compute");
            // A rule wants a number here and takes any. The formula then needs something else to hold it.
            if (converted(op, doc)) return yes("compute_converted");
            String gap = exampled(op, doc);
            return gap == null ? yes("compute_example") : no("A rule asks for a number here but accepts any number. " + gap);
        }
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
        // An invoice that gives no exchange rate states its amounts unconverted: its rate was one. Once the rate is
        // proven from the company's own data, an amount in the rate's target currency follows it.
        Set<String> unstated = new LinkedHashSet<>();
        for (Op o : live) {
            if (o.op().equals("add") && !then.containsKey(o.path()) && standsAlone(o) && convertsInto(doc, o.path(), op.path())) {
                then.put(o.path(), "1");
                unstated.add(o.path());
            }
        }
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
            if (unstated.contains(ref)) {
                moved = true;
                continue;
            }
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

    /** True when the rules look at the number itself: another number in its place changes what fails. */
    private boolean weighed(Op op, BigDecimal target, InvoiceDoc doc, Report report) {
        Set<String> other = after(doc, op.path(), target.add(BigDecimal.ONE).toPlainString());
        return other == null || !other.equals(fatal(report));
    }

    private static final Pattern CONVERSION = Pattern.compile("round\\((/\\S+) \\* (/\\S+), 2\\)");

    /**
     * True when the formula restates one amount of the invoice in another currency: the same field, held once in
     * the currency the invoice's exchange rate converts from and once in the currency it converts into.
     */
    private static boolean converted(Op op, InvoiceDoc doc) {
        Matcher m = CONVERSION.matcher(op.proof().expr().strip());
        if (!m.matches()) return false;
        String amount = m.group(1), rate = m.group(2);
        if (!InvoiceDoc.generic(amount).equals(InvoiceDoc.generic(op.path())) || !convertsInto(doc, rate, op.path())) return false;
        String from = doc.get(rate.substring(0, rate.lastIndexOf('/')) + "/cbc:SourceCurrencyCode[1]");
        return from.strip().equals(doc.get(amount + "/@currencyID"));
    }

    /**
     * Null when the publisher's own example invoices compute this field by this formula: at least two of them
     * carry the field in the same kind of group with a number that is not zero, and the formula gives that number
     * in every one that carries it. Otherwise the reason.
     */
    private String exampled(Op op, InvoiceDoc doc) {
        // The examples can vouch for how fields relate, not for a number written into the formula: their rate
        // typed out as a constant would agree with every one of them.
        String bare = op.proof().expr().replaceAll("/[^\\s,()]+", "").replaceAll(",\\s*\\d+\\s*\\)", ")");
        if (bare.matches(".*\\d.*")) return "The formula holds a number of its own.";
        Map<String, String> marks = marks(doc, op.path());
        if (marks.isEmpty()) return "Nothing tells this group from others of its kind.";
        int confirmed = 0;
        for (Map<String, String> example : PackExamples.passing(validator, pack, version)) {
            for (String at : occurrences(example, op.path(), marks)) {
                BigDecimal written = Values.decimal(example.get(at));
                Map<String, String> rest = new LinkedHashMap<>(example);
                rest.remove(at);
                BigDecimal computed;
                try {
                    computed = Expr.eval(op.proof().expr(), rest).value();
                } catch (IllegalArgumentException e) {
                    continue;
                }
                if (written == null || computed.compareTo(written) != 0) return "The publisher's examples do not compute it this way.";
                if (written.signum() != 0) confirmed++;
            }
        }
        return confirmed >= 2 ? null : "Fewer than two of the publisher's examples show how it is computed.";
    }

    /** What tells one group from others of its kind: its plain, non-numeric values next to the field. */
    private static Map<String, String> marks(InvoiceDoc doc, String path) {
        String group = path.substring(0, path.lastIndexOf('/'));
        Map<String, String> marks = new LinkedHashMap<>();
        for (Map.Entry<String, String> leaf : doc.leaves().entrySet()) {
            String at = leaf.getKey();
            if (!at.startsWith(group + "/") || at.equals(path) || at.contains("/@")) continue;
            String rest = at.substring(group.length());
            if (rest.indexOf('/', 1) >= 0 || leaf.getValue() == null || Values.decimal(leaf.getValue()) != null) continue;
            marks.put(rest, leaf.getValue().strip());
        }
        return marks;
    }

    /** Where an example invoice carries the same field in a group with the same marks. */
    private static List<String> occurrences(Map<String, String> example, String path, Map<String, String> marks) {
        String field = path.substring(path.lastIndexOf('/'));
        List<String> out = new ArrayList<>();
        for (String at : example.keySet()) {
            if (!at.endsWith(field) || !InvoiceDoc.generic(at).equals(InvoiceDoc.generic(path))) continue;
            String group = at.substring(0, at.length() - field.length());
            if (marks.entrySet().stream().allMatch(k -> k.getValue().equals(strip(example.get(group + k.getKey()))))) out.add(at);
        }
        return out;
    }

    /** A change whose proof does not lean on the rest of the invoice: the company's data, a paper, or a person. */
    private static boolean standsAlone(Op o) {
        return List.of("record", "document", "human").contains(o.proof().kind());
    }

    /** True when the first address is an exchange rate and the second an amount stated in the currency it converts into. */
    private static boolean convertsInto(InvoiceDoc doc, String rate, String amount) {
        if (!rate.endsWith("/cbc:CalculationRate[1]")) return false;
        String group = rate.substring(0, rate.lastIndexOf('/'));
        String from = doc.get(group + "/cbc:SourceCurrencyCode[1]"), to = doc.get(group + "/cbc:TargetCurrencyCode[1]");
        return from != null && to != null && !from.strip().equals(to.strip()) && to.strip().equals(doc.get(amount + "/@currencyID"));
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
            Matcher plain = ANCHORED.matcher(lit.strip());
            if (plain.matches()) out.add(plain.group(1));
        }
        return out;
    }

    /** A pattern that is only a fixed beginning: the beginning itself is a value that matches it. */
    private static final Pattern ANCHORED = Pattern.compile("\\^([A-Za-z0-9:_@-]+)\\$?");

    /**
     * True when writing the value removes at least one failure, adds none, and leaves no failure sitting on the
     * value itself. A fixed value that quiets one rule while another still rejects the same field settles nothing.
     */
    public boolean settles(InvoiceDoc base, String path, String value, Set<String> before) {
        InvoiceDoc trial = trial(base, path, value);
        if (trial == null) return false;
        Report report = validate(trial);
        Set<String> after = fatal(report);
        if (!before.containsAll(after) || after.size() >= before.size()) return false;
        String element = InvoiceDoc.elementOf(path);
        return report.findings().stream().noneMatch(f -> f.fatal() && element.equals(Locations.address(f.location())));
    }

    /**
     * Of several values the rules allow, the one that keeps the most of what the invoice already says: it adds
     * the fewest words the invoice did not use, and among those it is at most two keystrokes away and strictly
     * closer than the rest. Null when nothing is written there or no single value stands out.
     */
    public static String nearest(String current, List<String> allowed) {
        if (current == null || current.isBlank() || allowed.isEmpty()) return null;
        String now = current.strip();
        Set<String> said = words(now);
        int fewest = allowed.stream().mapToInt(a -> added(a, said)).min().getAsInt();
        List<String> least = allowed.stream().filter(a -> added(a, said) == fewest).toList();
        if (least.size() == 1 && least.size() < allowed.size()) {
            // It must share a real word with what was written, or "adds least" says nothing.
            boolean shares = words(least.get(0)).stream().anyMatch(w -> w.length() >= 3 && said.contains(w));
            return shares ? least.get(0) : null;
        }
        String best = null;
        int bestDistance = Integer.MAX_VALUE;
        boolean tie = false;
        for (String a : least) {
            int d = distance(now, a);
            if (d < bestDistance) { best = a; bestDistance = d; tie = false; }
            else if (d == bestDistance) tie = true;
        }
        return tie || bestDistance > 2 ? null : best;
    }

    private static Set<String> words(String value) {
        Set<String> out = new LinkedHashSet<>();
        for (String w : value.toLowerCase(java.util.Locale.ROOT).split("[^a-z0-9]+")) if (!w.isEmpty()) out.add(w);
        return out;
    }

    private static int added(String candidate, Set<String> said) {
        return (int) words(candidate).stream().filter(w -> !said.contains(w)).count();
    }

    /**
     * Every value one keystroke away from the current one (a character dropped, or one of its own characters
     * typed again or in place of another). Used when a rule names no value: if exactly one of these passes,
     * the slip and its repair are both known.
     */
    public static Set<String> oneKeystroke(String current) {
        Set<String> out = new LinkedHashSet<>();
        if (current == null || current.isBlank() || current.length() > 16) return out;
        Set<Character> own = new LinkedHashSet<>();
        for (char c : current.toCharArray()) own.add(c);
        for (int i = 0; i < current.length(); i++) {
            out.add(current.substring(0, i) + current.substring(i + 1));
            for (char c : own) out.add(current.substring(0, i) + c + current.substring(i + 1));
        }
        for (int i = 0; i <= current.length(); i++) for (char c : own) out.add(current.substring(0, i) + c + current.substring(i));
        out.remove(current);
        out.remove("");
        return out.size() > 120 ? new LinkedHashSet<>() : out;
    }

    private static int distance(String a, String b) {
        int[] row = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) row[j] = j;
        for (int i = 1; i <= a.length(); i++) {
            int diagonal = row[0];
            row[0] = i;
            for (int j = 1; j <= b.length(); j++) {
                int above = row[j];
                row[j] = Math.min(Math.min(row[j] + 1, row[j - 1] + 1), diagonal + (a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1));
                diagonal = above;
            }
        }
        return row[b.length()];
    }

    private String[] rule(Op op, InvoiceDoc original, InvoiceDoc doc, Report report, List<Op> live) {
        String id = op.proof().rule();
        if (id == null) return no("No rule named.");
        InvoiceDoc plain = without(original, live, op);
        Report plainReport = plain == null ? null : validate(plain);
        // The format can tie values together so that none can be left out alone: a rate needs both its currencies,
        // an amount its currency. Rules are not read on such an invoice, so there the value is weighed against a
        // meaningless one in its place instead of against its absence.
        boolean standIn = op.op().equals("add") && (plain == null || malformed(plainReport)) && !malformed(report);
        InvoiceDoc base = standIn ? trial(doc, op.path(), DECOY) : plain;
        if (base == null) return no("The invoice cannot be put together without this change.");
        Report beforeReport = standIn ? validate(base) : plainReport;
        if (standIn && malformed(beforeReport)) return no("The format does not let this value be tested on its own.");
        List<Finding> fired = beforeReport.findings().stream().filter(f -> f.fatal() && f.ruleId().equals(id)).toList();
        Set<String> before = fatal(beforeReport);
        if (fired.isEmpty()) {
            if (standIn) return no("Rule " + id + " accepts a meaningless value here, so it does not say what belongs here.");
            // The rule is silent while the value is absent. It still decides the value when writing a
            // meaningless one there makes exactly this rule fail.
            if (base.exists(op.path())) return no("Rule " + id + " does not fail on this invoice.");
            fired = probe(base, op.path(), before).stream().filter(f -> f.ruleId().equals(id)).toList();
            if (fired.isEmpty()) return no("Rule " + id + " does not fail on this invoice, with or without a value here.");
        }
        if (!standIn && base.exists(op.path()) && !constrains(base, op.path(), id)) {
            return no("Rule " + id + " goes quiet when anything else is written here, so it does not say what belongs here. "
                    + "Changing this value would only move the invoice out of the rule's reach.");
        }
        Set<String> candidates = new LinkedHashSet<>();
        for (Finding f : fired) candidates.addAll(literals(f.test()));
        List<String> working = new ArrayList<>();
        for (String c : candidates) {
            if (working.stream().anyMatch(w -> Values.same(w, c))) continue;
            if (settles(base, op.path(), c, before)) working.add(c);
        }
        boolean added = standIn || !base.exists(op.path());
        if (working.isEmpty() && added) {
            // The rule names no fixed value, but it may say that this value repeats another one of the invoice.
            String echo = echo(base, op.path(), id, fired, before);
            if (echo != null) return Values.same(echo, op.value()) ? yes("rule_echo") : no("Rule " + id + " leaves only " + echo + ".");
        }
        if (working.isEmpty()) {
            // The rule names no value that works. One slip of the keyboard is still provable: of all values one
            // keystroke from what is written, exactly one passes.
            if (standIn || fired.stream().anyMatch(f -> !aboutOnly(f.test(), op.path()))) {
                return no("No value named by rule " + id + " makes it pass here, and the rule weighs this value against others.");
            }
            List<String> repairs = oneKeystroke(base.get(op.path())).stream().filter(c -> settles(base, op.path(), c, before)).toList();
            if (repairs.size() == 1 && Values.same(repairs.get(0), op.value())) return yes("rule_one_keystroke");
            return no(repairs.size() > 1 ? "More than one value a keystroke away passes rule " + id + " (" + repairs + ")."
                    : "No value named by rule " + id + " makes it pass here.");
        }
        if (working.size() > 1) {
            // Several values are allowed. The invoice already said something there: the allowed value it is
            // closest to keeps what was written, and only when no other is as close.
            String near = standIn ? null : nearest(base.get(op.path()), working);
            if (near == null) return no("Rule " + id + " allows " + working.size() + " values here (" + working + "), so the rule does not decide it.");
            if (!Values.same(near, op.value())) return no("Of the values rule " + id + " allows, " + near + " is closest to what the invoice says.");
            return yes("rule_nearest");
        }
        if (!Values.same(working.get(0), op.value())) return no("Rule " + id + " leaves only " + working.get(0) + ".");
        return yes("rule");
    }

    private static final Pattern BASIC = Pattern.compile("cbc:([A-Za-z]+)");
    /** More repeated values than this and the rule is not about one other field. */
    private static final int ECHOES = 8;

    /**
     * The one value a rule makes a new field repeat from elsewhere in the invoice, or null. The rule's test must
     * name the kind of field the value is taken from, the value must settle the rule, and the rule must really tie
     * the two together: with the value in place, a meaningless value in the other field makes the same rule fail
     * again. A rule that only checks a format accepts another party's number just as well, and is refused by that.
     */
    private String echo(InvoiceDoc base, String path, String id, List<Finding> fired, Set<String> before) {
        Set<String> names = new LinkedHashSet<>();
        for (Finding f : fired) {
            if (f.test() == null) continue;
            Matcher m = BASIC.matcher(f.test());
            while (m.find()) names.add("/cbc:" + m.group(1));
        }
        Map<String, List<String>> sources = new LinkedHashMap<>(); // value -> the fields that hold it
        for (Map.Entry<String, String> leaf : base.leaves().entrySet()) {
            String at = leaf.getKey(), value = leaf.getValue() == null ? "" : leaf.getValue().strip();
            if (at.equals(path) || at.contains("/@") || value.isEmpty()) continue;
            String generic = InvoiceDoc.generic(at);
            if (names.stream().noneMatch(generic::endsWith)) continue;
            sources.computeIfAbsent(value, k -> new ArrayList<>()).add(at);
        }
        if (sources.size() > ECHOES) return null;
        String found = null;
        for (Map.Entry<String, List<String>> e : sources.entrySet()) {
            if (!settles(base, path, e.getKey(), before)) continue;
            InvoiceDoc with = trial(base, path, e.getKey());
            boolean tied = e.getValue().stream().anyMatch(source -> {
                Set<String> broken = after(with, source, DECOY);
                return broken != null && broken.stream().anyMatch(k -> k.startsWith(id + "@"));
            });
            if (!tied) continue;
            if (found != null) return null;
            found = e.getKey();
        }
        return found;
    }

    /**
     * The weakest proof: the format needs a value here, no rule looks at it, and every example invoice the
     * publisher of the rules ships with the same kind of group writes the same value. It says what the publisher
     * writes there, not what a rule demands, and is reported under its own name.
     */
    private String[] example(Op op, InvoiceDoc original, InvoiceDoc doc, Report report, List<Op> live) {
        if (!op.op().equals("add") || op.path().contains("/@")) return no("An example can only back a new value.");
        Evidence.Mapped m = mappedAt(op.path(), doc.docType());
        if (m != null && m.ref() != null) return no("The company's own data feeds this field.");
        if (malformed(report)) return no("The invoice does not fit the format, so nothing can be said about this value.");
        InvoiceDoc base = without(original, live, op);
        if (base != null && !malformed(validate(base))) return no("The format does not need a value here.");
        Set<String> other = after(doc, op.path(), DECOY);
        if (other == null || !other.equals(fatal(report))) return no("A rule looks at this value, so an example cannot decide it.");
        Map<String, String> marks = marks(doc, op.path());
        if (marks.isEmpty()) return no("Nothing tells this group from others of its kind.");
        Set<String> written = written(op.path(), marks);
        if (written == null) return no("Fewer than two of the publisher's examples carry this group.");
        if (written.size() != 1) return no("The publisher's examples write different values here (" + written + ").");
        String value = written.iterator().next();
        if (!Values.same(value, op.value())) return no("The publisher's examples write " + value + " here.");
        return yes("pack_example");
    }

    private static final Pattern BREAKDOWN = Pattern.compile("(/\\w+)/cac:TaxTotal\\[\\d+]/cac:TaxSubtotal\\[\\d+]/cac:TaxCategory\\[1]/(cbc:\\w+\\[1])");
    private static final Pattern LINE_CATEGORY = Pattern.compile("(/\\w+/cac:\\w+Line\\[\\d+]/cac:Item\\[1]/cac:ClassifiedTaxCategory\\[1])/cbc:ID\\[1]");

    /**
     * The tax breakdown says again, per category and rate, what the lines of that category say. A value in a
     * breakdown's category follows its lines when every line of that category and rate states this value and at
     * least one of them came to state it through a change that stands on its own. What identifies the category,
     * its code and its rate, never moves this way, and neither does a value the company's own data feeds.
     */
    private String[] breakdown(Op op, InvoiceDoc doc, List<Op> live) {
        Matcher at = BREAKDOWN.matcher(op.path());
        if (op.op().equals("remove") || !at.matches()) return no("Only a value of a tax breakdown's category can follow the lines.");
        String leaf = "/" + at.group(2), category = op.path().substring(0, op.path().length() - leaf.length());
        if (leaf.equals("/cbc:ID[1]") || leaf.equals("/cbc:Percent[1]")) return no("The category's code and rate say which lines it sums. They do not follow from them.");
        Evidence.Mapped m = mappedAt(op.path(), doc.docType());
        if (m != null && m.ref() != null) return no("The company's own data feeds this field.");
        String id = doc.get(category + "/cbc:ID[1]");
        BigDecimal percent = Values.decimal(doc.get(category + "/cbc:Percent[1]"));
        if (id == null || id.isBlank()) return no("The breakdown does not say which category it is.");
        List<String> lines = new ArrayList<>();
        for (String path : doc.leaves().keySet()) {
            Matcher line = LINE_CATEGORY.matcher(path);
            if (!line.matches() || !Values.same(doc.get(path), id)) continue;
            BigDecimal p = Values.decimal(doc.get(line.group(1) + "/cbc:Percent[1]"));
            if (percent == null ? p == null : p != null && p.compareTo(percent) == 0) lines.add(line.group(1) + leaf);
        }
        if (lines.isEmpty()) return no("No line of the invoice is in this category.");
        for (String line : lines) {
            if (!Values.same(doc.get(line), op.value())) return no("Not every line of this category states " + op.value() + ".");
        }
        boolean proven = live.stream().anyMatch(o -> o != op && !o.op().equals("remove") && standsAlone(o) && lines.contains(o.path()));
        return proven ? yes("breakdown") : no("No line of this category came to state this value through a proven change.");
    }

    /**
     * What the publisher's example invoices write at a field, in groups that carry the given marks (address below
     * the group, value); null when fewer than two examples have such a group.
     */
    public Set<String> written(String path, Map<String, String> marks) {
        Set<String> written = new LinkedHashSet<>();
        int files = 0;
        for (Map<String, String> example : PackExamples.passing(validator, pack, version)) {
            List<String> here = occurrences(example, path, marks);
            for (String at : here) written.add(strip(example.get(at)));
            if (!here.isEmpty()) files++;
        }
        return files < 2 ? null : written;
    }

    private static String strip(String s) {
        return s == null ? null : s.strip();
    }

    private String[] human(Op op) {
        String answer = Answers.covering(answers, op.path());
        if (answer == null) return no("Nobody has answered a question about this field.");
        if (!Answers.says(answer, op.path(), op.value())) {
            return no(Answers.statement(answer) ? "The person's answer is a sentence, and it does not give this value for this field: " + answer.strip()
                    : "The person answered " + answer.strip() + ".");
        }
        return yes(Answers.statement(answer) ? "human_read" : "human");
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
        InvoiceDoc base = without(original, live, op);
        Set<String> before = fatal(validate(base));
        String held = onFile(under, base, before);
        if (held != null) return no(held);
        Set<String> after = fatal(report);
        if (after.stream().anyMatch(k -> !before.contains(k))) return no("Removing this only trades one failure for another.");
        if (after.containsAll(before)) return no("No rule asks for this removal.");
        return yes("unbacked");
    }

    /**
     * An empty record field is not the same as a fact that does not exist: the paper that gives it may be on file
     * and never keyed in. When a document filed under the record holds a number that the rules take at this very
     * field, and they do not take just anything there, the absence is not proven.
     */
    private String onFile(List<Evidence.Mapped> under, InvoiceDoc base, Set<String> before) {
        for (Evidence.Mapped m : under) {
            Evidence.Rec rec = m.ref() == null ? null : ev.records().get(m.ref());
            if (rec == null || m.path().contains("/@") || !base.exists(m.path())) continue;
            if (OffMap.DECOYS.stream().anyMatch(x -> improves(base, Op.set(m.path(), x, null), x, before))) continue;
            for (Tenant.Doc d : ev.documents().values()) {
                if (ev.filedUnder(d, rec).isEmpty()) continue;
                Set<String> tried = new LinkedHashSet<>();
                for (String raw : d.text().split("\\s+")) {
                    String t = raw.replaceAll("^[\\p{Punct}]+|[\\p{Punct}]+$", "");
                    if (t.length() < 4 || !t.matches(".*\\d.*") || !tried.add(t) || tried.size() > 60) continue;
                    if (improves(base, Op.set(m.path(), t, null), t, before)) {
                        return "Document " + d.id() + " (" + d.type().replace('_', ' ') + ") holds " + t + ", which the rules take at " + m.path()
                                + ". The record being empty does not show that there is nothing to write.";
                    }
                }
            }
        }
        return null;
    }
}
