package dev.secondpass.sourcefix;

import dev.secondpass.doc.InvoiceDoc;
import dev.secondpass.rules.Finding;
import dev.secondpass.rules.Report;
import dev.secondpass.rules.Validator;
import dev.secondpass.sourcefix.BatchAnswer.Cause;
import dev.secondpass.sourcefix.BatchAnswer.GroupExplain;
import dev.secondpass.sourcefix.BatchAnswer.Option;
import dev.secondpass.sourcefix.BatchAnswer.Question;
import dev.secondpass.sourcefix.BatchAnswer.RecordPatch;
import dev.secondpass.sourcefix.Candidates.Candidate;
import dev.secondpass.tenant.Connector.MapEntry;
import dev.secondpass.tenant.Evidence;
import dev.secondpass.tenant.Evidence.Mapped;
import dev.secondpass.tenant.Tenant;
import dev.secondpass.tenant.Transforms;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * Finds the one cause behind many rejected invoices of a batch and proves a fix by replay.
 *
 * <ol>
 * <li>Every rejected invoice is validated; each fatal finding is traced to the field-map entries that write
 *     the value it points at.</li>
 * <li>For each suspected entry, replacement entries from a closed space are tried ({@link Candidates}).</li>
 * <li>Each candidate is replayed: its values are written into the rejected invoices, which are validated
 *     again, and into the history invoices, where any changed value is harm.</li>
 * <li>A patch is returned only when the surviving candidates agree on every value. Otherwise the entry is
 *     named as the cause and the competing candidates become a question.</li>
 * </ol>
 * Deterministic; no language model.
 */
public final class SourceFix {
    /** Invoices validated per candidate before a full replay is spent on it. */
    static final int VALIDATION_SAMPLE = 16;
    /** Invoices on which a candidate's transform is tried before all of them are. */
    static final int TRANSFORM_SAMPLE = 32;
    /** Candidates that change history but are replayed in full anyway, to say how close they came. */
    static final int CLOSEST = 3;

    private static final Pattern NUMERIC = Pattern.compile("(Amount|Quantity|Percent)$");
    private static final Pattern SEPARATORS = Pattern.compile("[\\s\\u00A0\\-./]");

    private final Validator validator;
    private final List<RecordPatchSource> recordSources;

    public SourceFix(Validator validator) {
        this(validator, List.of());
    }

    /** {@code recordSources}: the extension point for later per-invoice correctors; empty today. */
    public SourceFix(Validator validator, List<RecordPatchSource> recordSources) {
        this.validator = validator;
        this.recordSources = List.copyOf(recordSources);
    }

    // ---- the invoices as the engine sees them ----

    /** A fatal finding, the addresses it points at, and the field-map entries (by path) that write there. */
    private record Hit(String ruleId, List<String> addresses, Set<String> entries) {}

    /** {@code edited}: entries (by path) whose value in the invoice is not what the field map gives, so the invoice was changed after export. */
    private record Rejected(String id, InvoiceDoc doc, Evidence ev, List<Mapped> mapped, List<Hit> hits, Set<String> keys, Set<String> edited) {
        List<Mapped> current(MapEntry e) {
            return mapped.stream().filter(m -> m.entry().path().equals(e.path())).toList();
        }
    }

    private record Past(String id, InvoiceDoc doc, Evidence ev) {}

    /** A group the engine would like to form. Higher priority (smaller number) claims a shared invoice first. */
    private record Proposal(int priority, int order, Cause cause, List<String> caseIds, GroupExplain explain,
                            Question question, MapEntry patch, RecordPatch recordPatch) {}

    /** Everything one run needs to know about where it runs. */
    private final class Run {
        final String pack, version;
        final Tenant tenant;
        final InvoiceDoc.ChildOrder order;
        final List<Past> history;

        Run(String pack, String version, Tenant tenant, List<Past> history) {
            this.pack = pack;
            this.version = version;
            this.tenant = tenant;
            this.order = validator.schema(validator.pack(pack, version));
            this.history = history;
        }
    }

    // ---- entry point ----

    public BatchAnswer run(Batch batch, Tenant tenant) {
        long start = System.nanoTime();
        List<Past> history = batch.history().parallelStream()
                .map(h -> new Past(h.id(), h.doc(), Evidence.link(tenant, h.doc()))).toList();
        Run run = new Run(batch.pack(), batch.version(), tenant, history);
        List<Rejected> rejected = batch.cases().parallelStream().map(c -> analyse(run, c)).toList();

        // Group invoices by every entry a finding was traced to; the field map's order keeps the result stable.
        Map<String, List<Rejected>> byEntry = new LinkedHashMap<>();
        for (MapEntry e : tenant.connector().fieldMap()) byEntry.put(e.path(), new ArrayList<>());
        for (Rejected r : rejected) {
            for (Hit h : r.hits()) for (String path : h.entries()) {
                List<Rejected> g = byEntry.get(path);
                if (g != null && !g.contains(r)) g.add(r);
            }
        }
        List<Proposal> proposals = new ArrayList<>();
        int order = 0;
        for (MapEntry e : tenant.connector().fieldMap()) {
            List<Rejected> group = byEntry.get(e.path());
            if (group.isEmpty()) continue;
            proposals.addAll(analyseEntry(run, e, group, order));
            order += 10;
        }
        return assemble(batch, rejected, adoptUntraced(run, rejected, proposals), start);
    }

    /**
     * A rejected invoice whose findings point at no field-map entry (the document format broke, so no rule was
     * read) has the cause of a patch already decided on, when that patch alone makes it pass.
     */
    private List<Proposal> adoptUntraced(Run run, List<Rejected> rejected, List<Proposal> proposals) {
        Set<String> traced = new HashSet<>();
        for (Proposal p : proposals) traced.addAll(p.caseIds());
        List<Proposal> out = new ArrayList<>();
        for (Proposal p : proposals) {
            if (p.patch() == null) { out.add(p); continue; }
            List<String> ids = new ArrayList<>(p.caseIds());
            for (Rejected r : rejected) {
                if (traced.contains(r.id())) continue;
                List<Mapped> values = r.ev().mapped(p.patch(), r.doc().docType());
                if (values.isEmpty() || values.stream().anyMatch(m -> m.error() != null)) continue;
                InvoiceDoc d = write(r.doc(), values, run.order);
                if (d != null && validator.validate(run.pack, run.version, d).passes()) { ids.add(r.id()); traced.add(r.id()); }
            }
            int adopted = ids.size() - p.caseIds().size();
        if (adopted == 0) { out.add(p); continue; }
        GroupExplain x = p.explain();
        List<String> notes = new ArrayList<>(x.notes() == null ? List.of() : x.notes());
        notes.add(adopted + " more rejected invoice(s) do not fit the document format, so no rule was read on them and nothing pointed at"
                + " this entry. Each passes the official check once the entry is changed and nothing else is, so they belong to this cause.");
        out.add(new Proposal(p.priority(), p.order(), p.cause(), ids, new GroupExplain(x.cause(), x.cases(), x.fingerprint(), x.suspectedEntry(),
                x.candidatesTried(), x.eliminatedBeforeReplay(), x.replayed(), x.decision(), notes, x.suspectHistory(), adopted),
                p.question(), p.patch(), p.recordPatch()));
        }
        return out;
    }

    private Rejected analyse(Run run, Batch.Item item) {
        InvoiceDoc doc = item.doc();
        Report report = validator.validate(run.pack, run.version, doc);
        Evidence ev = Evidence.link(run.tenant, doc);
        List<Mapped> mapped = ev.mapped(doc.docType());
        List<Hit> hits = hits(report, doc, mapped);
        Set<String> edited = new LinkedHashSet<>();
        for (Mapped m : mapped) {
            if (m.error() == null && !same(m.path(), doc.get(m.path()), m.value())) edited.add(m.entry().path());
        }
        return new Rejected(item.id(), doc, ev, mapped, hits, keys(hits), edited);
    }

    private static List<Hit> hits(Report report, InvoiceDoc doc, List<Mapped> mapped) {
        List<Hit> out = new ArrayList<>();
        for (Finding f : report.findings()) {
            if (!f.fatal()) continue;
            List<String> addresses = Addresses.of(f, doc);
            out.add(new Hit(f.ruleId(), addresses, link(f, addresses, mapped)));
        }
        return out;
    }

    /**
     * The entries a finding concerns: those writing exactly the address it points at (or an attribute of it);
     * failing that, those writing below it whose element the rule's test names.
     */
    private static Set<String> link(Finding f, List<String> addresses, List<Mapped> mapped) {
        Set<String> exact = new LinkedHashSet<>();
        Set<String> named = new LinkedHashSet<>();
        for (String a : addresses) {
            for (Mapped m : mapped) {
                String p = m.path();
                if (p.equals(a) || InvoiceDoc.elementOf(p).equals(a)) exact.add(m.entry().path());
                else if (p.startsWith(a + "/") && mentions(f.test(), Addresses.localName(p))) named.add(m.entry().path());
            }
        }
        return exact.isEmpty() ? named : exact;
    }

    private static boolean mentions(String test, String name) {
        return test != null && Pattern.compile("(?<![A-Za-z0-9])" + Pattern.quote(name) + "(?![A-Za-z0-9])").matcher(test).find();
    }

    /** What identifies a finding across invoices: rule and generic address. */
    private static Set<String> keys(List<Hit> hits) {
        Set<String> out = new LinkedHashSet<>();
        for (Hit h : hits) {
            if (h.addresses().isEmpty()) out.add(h.ruleId() + "@?");
            for (String a : h.addresses()) out.add(h.ruleId() + "@" + InvoiceDoc.generic(a));
        }
        return out;
    }

    // ---- one suspected entry ----

    /** A different source field that no sent invoice confirms is proposed only when it repairs invoices of at least this many records. */
    private static final int SEVERAL_RECORDS = 3;

    private List<Proposal> analyseEntry(Run run, MapEntry e, List<Rejected> group, int order) {
        List<Proposal> out = new ArrayList<>();
        Cause entryCause = new Cause("mapping", e.path());

        List<Rejected> rest = group;
        if (rest.isEmpty()) return out;

        if (e.from() == null || Transforms.name(Candidates.via(e)).equals("const")) {
            // A constant entry: replacing it would mean inventing a constant, which this engine never does.
            List<String> ids = rest.stream().map(Rejected::id).toList();
            String decision = "The entry writes the constant '" + Transforms.arg(Candidates.via(e)) + "', which the rules reject. Constants are not searched.";
            out.add(new Proposal(2, order, entryCause, ids, explain(entryCause, ids.size(), rest, e, 0, Map.of(), List.of(), decision, List.of(), List.of()),
                    new Question(entryCause, "Which value should the entry for " + e.path() + " write?", List.of()), null, null));
            return out;
        }

        // Invoices changed after export say nothing about the mapping: they are left out of the search.
        List<Rejected> clean = rest.stream().filter(r -> editedNear(r, e).isEmpty()).toList();
        Search s = clean.isEmpty() ? new Search() : search(run, e, clean);
        List<Trial> survivors = s.trials.stream().filter(Trial::survives).toList();
        Set<String> sources = new LinkedHashSet<>();
        for (Rejected r : clean) for (Mapped m : r.current(e)) if (m.ref() != null) sources.add(m.ref());
        boolean witnessed = survivors.stream().anyMatch(t -> t.witnesses > 0);
        Set<String> claimed = new LinkedHashSet<>();

        if (!survivors.isEmpty() && (sources.size() >= 2 || witnessed)) {
            Map<String, Trial> bySignature = new LinkedHashMap<>();
            for (Trial t : survivors) bySignature.putIfAbsent(t.signature, t);   // survivors are cheapest first
            Trial best = survivors.get(0);
            List<String> notes = new ArrayList<>();
            if (bySignature.size() == 1) {
                claimed.addAll(best.fixedIds);
                List<String> ids = ordered(clean, claimed);
                boolean sameSource = best.c.entry().from().equals(e.from());
                if (survivors.size() > 1) notes.add(survivors.size() + " surviving candidates write identical values on every invoice; the smallest change was kept.");
                boolean onlyField = best.fixed == clean.size() && sources.size() >= SEVERAL_RECORDS;
                if (!sameSource && best.witnesses == 0 && onlyField) {
                    notes.add("No sent invoice carries this field, so none confirms the new source. It is proposed because it is the only field in the "
                            + "company's records that repairs all " + clean.size() + " rejected invoices, across " + sources.size() + " different records.");
                }
                if (sameSource || best.witnesses > 0 || onlyField) {
                    String decision = "Patched. " + describe(best.c.entry()) + " fixes " + best.fixed + " of " + clean.size()
                            + " rejected invoices, changes none of the " + best.covered + " history invoices it reaches"
                            + (best.witnesses > 0 ? " and reproduces " + best.witnesses + " of them exactly" : "") + ".";
                    out.add(new Proposal(0, order, entryCause, ids, explain(entryCause, ids.size(), clean, e, s.tried, s.eliminated, s.trials, decision, notes, List.of()),
                            null, best.c.entry(), null));
                } else {
                    String decision = "Not patched. " + describe(best.c.entry()) + " fixes " + best.fixed + " of " + clean.size()
                            + " rejected invoices, but it reads a different source field and no history invoice confirms that field.";
                    out.add(new Proposal(0, order, entryCause, ids, explain(entryCause, ids.size(), clean, e, s.tried, s.eliminated, s.trials, decision, notes, List.of()),
                            new Question(entryCause, "Should " + e.path() + " be filled from " + best.c.entry().from() + "? No history invoice shows which field is right.",
                                    options(List.of(best), clean)), null, null));
                }
            } else {
                for (Trial t : survivors) claimed.addAll(t.fixedIds);
                List<String> ids = ordered(clean, claimed);
                String decision = "Not patched. " + bySignature.size() + " candidates fix the rejected invoices without changing history, "
                        + "but they write different values, and nothing in the data shows which one is true.";
                out.add(new Proposal(0, order, entryCause, ids, explain(entryCause, ids.size(), clean, e, s.tried, s.eliminated, s.trials, decision, notes, List.of()),
                        new Question(entryCause, "Which source should " + e.path() + " be filled from?", options(new ArrayList<>(bySignature.values()), clean)), null, null));
            }
        }

        List<Rejected> unclaimed = rest.stream().filter(r -> !claimed.contains(r.id())).toList();
        List<Rejected> residual = new ArrayList<>();
        out.addAll(missingKeys(e, unclaimed, residual, order));
        if (!residual.isEmpty()) out.addAll(residual(run, e, residual, s, sources.size(), order));
        return out;
    }

    /**
     * A lookup table without the key, where no other entry over the company's own data repairs the group: the
     * table is named and the code is asked for. A code is never made up.
     */
    private List<Proposal> missingKeys(MapEntry e, List<Rejected> group, List<Rejected> rest, int order) {
        List<Proposal> out = new ArrayList<>();
        Cause entryCause = new Cause("mapping", e.path());
        Map<String, List<String>> missingKeys = new TreeMap<>();
        for (Rejected r : group) {
            Optional<Mapped> miss = r.current(e).stream()
                    .filter(m -> m.error() != null && m.error().startsWith("Lookup table")).findFirst();
            if (miss.isPresent()) missingKeys.computeIfAbsent(miss.get().raw(), k -> new ArrayList<>()).add(r.id());
            else rest.add(r);
        }
        if (!missingKeys.isEmpty()) {
            List<String> ids = missingKeys.values().stream().flatMap(List::stream).toList();
            String table = Transforms.arg(Candidates.via(e));
            String keys = missingKeys.keySet().stream().map(k -> "'" + k + "'").collect(Collectors.joining(", "));
            String decision = "Lookup table " + table + " has no entry for " + keys + ", and no other table or field in the company's data repairs these invoices."
                    + " A code is not made up: the key has to be added to the table.";
            List<Option> options = missingKeys.entrySet().stream()
                    .map(k -> new Option(e.from(), e.via(), null, null, "missing key '" + k.getKey() + "' (" + k.getValue().size() + " invoices)")).toList();
            out.add(new Proposal(1, order, entryCause, ids,
                    explain(entryCause, ids.size(), group, e, 0, Map.of(), List.of(), decision, List.of(), List.of()),
                    new Question(entryCause, "Which code should lookup table " + table + " give for " + keys + "?", options), null, null));
        }
        return out;
    }

    /** What is left of an entry's group after the mapping search: transform failures, edited invoices, broken master records. */
    private List<Proposal> residual(Run run, MapEntry e, List<Rejected> residual, Search s, int sourceCount, int order) {
        List<Proposal> out = new ArrayList<>();
        Cause entryCause = new Cause("mapping", e.path());
        List<Rejected> failing = new ArrayList<>();
        List<Rejected> differs = new ArrayList<>();
        Map<String, List<Rejected>> bySource = new LinkedHashMap<>();
        Map<String, Mapped> sourceValue = new LinkedHashMap<>();
        for (Rejected r : residual) {
            List<Mapped> cur = r.current(e);
            if (cur.isEmpty()) continue;   // nothing links this invoice to a record: left to the unknown groups
            if (cur.stream().anyMatch(m -> m.error() != null)) {
                failing.add(r);
            } else if (!editedNear(r, e).isEmpty()) {
                differs.add(r);
            } else {
                Mapped m = failingValue(r, e, cur);
                String key = m.ref() + ":" + m.field();
                bySource.computeIfAbsent(key, k -> new ArrayList<>()).add(r);
                sourceValue.putIfAbsent(key, m);
            }
        }
        // Closest first: fixes the most, keeps the entry's own source field, then changes the least history.
        Set<String> shown = new HashSet<>();
        List<Trial> closest = s.trials.stream().filter(t -> t.fixed > 0).sorted(Comparator.comparingInt((Trial t) -> -t.fixed)
                .thenComparing(t -> !Objects.equals(t.c.entry().from(), e.from())).thenComparingInt(Trial::harm).thenComparingInt(t -> t.c.cost())).filter(t -> shown.add(t.signature)).limit(CLOSEST).toList();

        if (!failing.isEmpty()) {
            List<String> ids = failing.stream().map(Rejected::id).toList();
            List<String> notes = new ArrayList<>();
            List<String> suspects = new ArrayList<>();
            String decision = "Not patched. The entry's transform fails on these records"
                    + (closest.isEmpty() ? " and no candidate fixes them." : ", and every candidate that fixes them changes history invoices that pass today.");
            if (!closest.isEmpty()) suspects = swappedDates(run, e, closest.get(0), failing, notes);
            out.add(new Proposal(2, order + 1, entryCause, ids, explain(entryCause, ids.size(), failing, e, s.tried, s.eliminated, s.trials, decision, notes, suspects),
                    new Question(entryCause, "The entry for " + e.path() + " cannot read these records. Which replacement is right?", options(closest, failing)), null, null));
        }
        Map<String, List<Rejected>> byEdit = new TreeMap<>();
        for (Rejected r : differs) byEdit.computeIfAbsent(String.join(", ", editedNear(r, e)), k -> new ArrayList<>()).add(r);
        for (Map.Entry<String, List<Rejected>> d : byEdit.entrySet()) {
            Cause c = new Cause("unknown", "the invoices hold a value at " + d.getKey()
                    + " that is not what the field map gives; they were changed after the export");
            List<String> ids = d.getValue().stream().map(Rejected::id).toList();
            out.add(new Proposal(3, order + 2, c, ids, explain(c, ids.size(), d.getValue(), e, s.tried, s.eliminated, s.trials,
                    "No patch. Regenerating these invoices with the current field map would change them, so the mapping is not what broke them.", List.of(), List.of()), null, null, null));
        }
        for (Map.Entry<String, List<Rejected>> src : bySource.entrySet()) {
            out.add(sourceRecord(run, e, sourceValue.get(src.getKey()), src.getValue(), s, sourceCount, order + 3));
        }
        return out;
    }

    /** Entries linked to the same findings as {@code e} whose invoice value is not what the field map gives. */
    private static List<String> editedNear(Rejected r, MapEntry e) {
        Set<String> out = new LinkedHashSet<>();
        for (Hit h : r.hits()) {
            if (!h.entries().contains(e.path())) continue;
            for (String p : h.entries()) if (r.edited().contains(p)) out.add(p);
        }
        return new ArrayList<>(out);
    }

    /** The value of the entry that a finding actually points at (a repeated entry writes several). */
    private static Mapped failingValue(Rejected r, MapEntry e, List<Mapped> cur) {
        for (Hit h : r.hits()) {
            if (!h.entries().contains(e.path())) continue;
            for (Mapped m : cur) for (String a : h.addresses()) {
                if (m.path().equals(a) || m.path().startsWith(a + "/") || InvoiceDoc.elementOf(m.path()).equals(a)) return m;
            }
        }
        return cur.get(0);
    }

    /** The mapping did its job and the bad value comes from one master record. Patch it only when replay proves a value that adds nothing new. */
    private Proposal sourceRecord(Run run, MapEntry e, Mapped m, List<Rejected> members, Search s, int sourceCount, int order) {
        String type = m.ref().substring(0, m.ref().indexOf(':'));
        String key = m.ref().substring(m.ref().indexOf(':') + 1);
        Cause cause = new Cause("source_record", m.ref() + ":" + m.field());
        List<String> ids = members.stream().map(Rejected::id).toList();
        List<String> notes = new ArrayList<>();
        notes.add("The current entry reproduces the rejected value exactly, so the mapping did its job; the value comes from " + m.ref() + " field " + m.field() + ".");
        if (sourceCount > 1) notes.add("No candidate entry fixes the group without changing history, so each broken record is its own cause.");

        List<String> offers = new ArrayList<>();
        String stripped = m.raw() == null ? null : SEPARATORS.matcher(m.raw()).replaceAll("");
        if (stripped != null && !stripped.isEmpty() && !stripped.equals(m.raw())) offers.add(stripped);
        RecordPatchSource.SourceRecordCause asked = new RecordPatchSource.SourceRecordCause(type, key, m.field(), m.raw(), ids);
        for (RecordPatchSource src : recordSources) src.propose(asked).ifPresent(offers::add);

        for (String value : offers) {
            int fixed = replayRecordValue(run, e, m, members, value);
            if (fixed == members.size()) {
                String how = value.equals(stripped)
                        ? "The stored value '" + m.raw() + "' becomes '" + value + "' by removing spaces, dashes, dots and slashes only: no character is added or changed."
                        : "Value offered by a record-patch source.";
                String decision = "Record patched. " + how + " Replay: all " + members.size() + " invoices clear the finding.";
                return new Proposal(4, order, cause, ids, explain(cause, ids.size(), members, e, s.tried, s.eliminated, s.trials, decision, notes, List.of()),
                        null, null, new RecordPatch(m.ref(), m.field(), value));
            }
            notes.add("Tried '" + value + "' for " + m.field() + ": " + fixed + " of " + members.size() + " invoices cleared the finding, so it is not used.");
        }

        List<Option> options = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (Past p : run.history) {
            for (Mapped hm : p.ev().mapped(e, p.doc().docType())) {
                if (!m.ref().equals(hm.ref()) || !m.field().equals(hm.field())) continue;
                String v = p.doc().get(hm.path());
                if (v != null && seen.add(v)) options.add(new Option(null, null, v, null, "written on history invoice " + p.id() + " for this record; not proof that it is still valid"));
            }
        }
        String rules = members.stream().flatMap(r -> r.hits().stream()).filter(h -> h.entries().contains(e.path()))
                .map(Hit::ruleId).distinct().sorted().collect(Collectors.joining(", "));
        String decision = "Not patched. The tenant's data does not show the correct " + m.field() + " for " + m.ref() + "; a person has to supply it.";
        return new Proposal(4, order, cause, ids, explain(cause, ids.size(), members, e, s.tried, s.eliminated, s.trials, decision, notes, List.of()),
                new Question(cause, "The " + m.field() + " of " + m.ref() + " is '" + m.raw() + "' and fails " + rules + " on " + members.size()
                        + " invoices. What is the correct value?", options), null, null);
    }

    private int replayRecordValue(Run run, MapEntry e, Mapped m, List<Rejected> members, String value) {
        String written;
        try {
            written = Transforms.apply(Candidates.via(e), value, run.tenant.connector().lookups());
        } catch (Transforms.Failed f) {
            return 0;
        }
        return (int) members.parallelStream().filter(r -> {
            List<Mapped> vals = r.current(e).stream()
                    .map(x -> x.ref() != null && x.ref().equals(m.ref()) && x.field().equals(m.field())
                            ? new Mapped(x.path(), x.entry(), x.ref(), x.field(), value, written, null) : x).toList();
            return fixes(run, e, r, vals);
        }).count();
    }

    /**
     * When the closest candidate is a date pattern that reads every record of the column while the current
     * pattern cannot, the history invoices it would change were most likely issued with the wrong date.
     */
    private List<String> swappedDates(Run run, MapEntry e, Trial closest, List<Rejected> failing, List<String> notes) {
        MapEntry c = closest.c.entry();
        if (!Transforms.name(Candidates.via(e)).equals("date") || !Transforms.name(Candidates.via(c)).equals("date")
                || !c.from().equals(e.from()) || closest.failures > 0 || closest.changedHistory.isEmpty()) return List.of();
        notes.add(describe(c) + " reads every value of " + e.from() + " in the batch and its history (" + (failing.size() + closest.covered)
                + " records); the current pattern " + Transforms.arg(Candidates.via(e)) + " cannot read " + failing.size() + " of them.");
        notes.add("Under " + Transforms.arg(Candidates.via(c)) + ", " + closest.changedHistory.size() + " history invoices that pass today would get a different date."
                + " They pass, but they were most likely issued with day and month swapped: a person should check them.");
        return closest.changedHistory;
    }

    // ---- search and replay ----

    /** One candidate and what replay showed about it. */
    private static final class Trial {
        final Candidate c;
        int failures, rejectedChanged, covered, historyChanged, witnesses;
        int sampleFixed = -1, sampleSize = -1, fixed = -1, pass = -1, introduced = -1;
        String outcome;
        List<List<Mapped>> values;
        String signature;
        Set<String> fixedIds = Set.of();
        List<String> changedHistory = List.of();

        Trial(Candidate c) { this.c = c; }

        int harm() { return historyChanged + failures; }

        boolean survives() { return fixed > 0 && harm() == 0; }

        BatchAnswer.Trial report() {
            return new BatchAnswer.Trial(c.entry().from(), c.entry().via(), c.cost(), rejectedChanged, failures, covered, historyChanged,
                    witnesses, sampleFixed, sampleSize, fixed, pass, introduced, outcome);
        }
    }

    private static final class Search {
        int tried;
        final Map<String, Integer> eliminated = new LinkedHashMap<>();
        final List<Trial> trials = new ArrayList<>();   // the ones that reached validation, cheapest first

        void drop(String why) { eliminated.merge(why, 1, Integer::sum); }
    }

    private Search search(Run run, MapEntry e, List<Rejected> group) {
        Search s = new Search();
        Map<String, Set<String>> fields = new LinkedHashMap<>();
        for (Rejected r : group.subList(0, Math.min(50, group.size()))) {
            for (Evidence.Rec rec : r.ev().records().values()) fields.computeIfAbsent(rec.type(), k -> new LinkedHashSet<>()).addAll(Candidates.fieldsOf(rec.data()));
        }
        Set<String> tables = run.tenant.connector().lookups() == null ? Set.of() : run.tenant.connector().lookups().keySet();
        List<Candidate> candidates = Candidates.forEntry(e, fields, tables);
        s.tried = candidates.size();
        List<Integer> transformSample = spread(group.size(), TRANSFORM_SAMPLE);

        List<Trial> alive = new ArrayList<>();
        for (Candidate c : candidates) {
            boolean ok = true;
            for (int i : transformSample) {
                Rejected r = group.get(i);
                if (r.ev().mapped(c.entry(), r.doc().docType()).stream().anyMatch(m -> m.error() != null)) { ok = false; break; }
            }
            if (!ok) { s.drop("a transform fails on a record"); continue; }
            alive.add(new Trial(c));
        }
        List<Trial> next = new ArrayList<>();
        for (Trial t : alive) {
            if (!regenerate(t, group)) { s.drop("a transform fails on a record"); continue; }
            if (t.rejectedChanged == 0) { s.drop("writes what the rejected invoices already hold"); continue; }
            next.add(t);
        }
        alive = next;
        for (Trial t : alive) history(run, e, t);

        // Candidates that write identical values on the rejected invoices validate identically: replay each set once.
        Map<String, List<Trial>> same = new LinkedHashMap<>();
        for (Trial t : alive) same.computeIfAbsent(t.signature, k -> new ArrayList<>()).add(t);
        List<Integer> validationSample = spread(group.size(), VALIDATION_SAMPLE);
        List<List<Trial>> promising = new ArrayList<>();
        for (List<Trial> ts : same.values()) {
            Trial t = ts.get(0);
            List<String> sampleIds = new ArrayList<>();
            int fixedInSample = (int) validationSample.parallelStream().filter(i -> fixes(run, e, group.get(i), t.values.get(i))).count();
            for (Trial x : ts) { x.sampleFixed = fixedInSample; x.sampleSize = validationSample.size(); }
            if (fixedInSample == 0) { ts.forEach(x -> s.drop("fixes none of the sampled rejected invoices")); continue; }
            promising.add(ts);
        }
        List<List<Trial>> harmless = promising.stream().filter(ts -> ts.stream().anyMatch(t -> t.harm() == 0)).toList();
        List<List<Trial>> harmful = promising.stream().filter(ts -> ts.stream().noneMatch(t -> t.harm() == 0))
                .sorted(Comparator.comparingInt((List<Trial> ts) -> -ts.get(0).sampleFixed).thenComparingInt(ts -> ts.get(0).harm())).toList();
        List<List<Trial>> replay = new ArrayList<>(harmless);
        replay.addAll(harmful.subList(0, Math.min(CLOSEST, harmful.size())));
        for (List<Trial> ts : harmful.subList(Math.min(CLOSEST, harmful.size()), harmful.size())) {
            ts.forEach(x -> s.drop("changes history invoices (not replayed in full)"));
        }
        for (List<Trial> ts : replay) {
            Trial t = ts.get(0);
            Set<String> fixedIds = IntStream.range(0, group.size()).parallel().filter(i -> fixes(run, e, group.get(i), t.values.get(i)))
                    .mapToObj(i -> group.get(i).id()).collect(Collectors.toSet());
            int[] counts = passAndIntroduced(run, e, group, t);
            for (Trial x : ts) {
                x.fixed = fixedIds.size();
                x.fixedIds = fixedIds;
                x.pass = counts[0];
                x.introduced = counts[1];
                x.outcome = x.harm() > 0 ? "changes history" : x.survives() ? "survives" : "fixes nothing";
                s.trials.add(x);
            }
        }
        s.trials.sort(Comparator.comparingInt((Trial t) -> t.survives() ? 0 : 1).thenComparingInt(t -> t.c.cost()));
        return s;
    }

    /**
     * Computes the candidate's values on every rejected invoice. False when a transform fails on one.
     * A value counts as changed when it is not exactly what the current entry wrote (the raw source text where the current entry failed).
     */
    private static boolean regenerate(Trial t, List<Rejected> group) {
        List<List<Mapped>> values = new ArrayList<>(group.size());
        StringBuilder sig = new StringBuilder();
        int changed = 0;
        for (Rejected r : group) {
            List<Mapped> vals = r.ev().mapped(t.c.entry(), r.doc().docType());
            for (Mapped m : vals) if (m.error() != null) return false;
            Map<String, String> before = new LinkedHashMap<>();
            for (Mapped m : r.current(t.c.entry())) before.put(m.path(), m.error() == null ? m.value() : m.raw());
            boolean differs = false;
            for (Mapped m : vals) {
                sig.append(m.path()).append('=').append(m.value()).append('\u0001');
                if (!Objects.equals(before.remove(m.path()), m.value())) differs = true;
            }
            if (before.values().stream().anyMatch(v -> v != null)) differs = true;
            sig.append('\u0002');
            if (differs) changed++;
            values.add(vals);
        }
        t.values = values;
        t.signature = sig.toString();
        t.rejectedChanged = changed;
        return true;
    }

    /** Harm: history invoices whose value would change, and records on which the transform fails. */
    private static void history(Run run, MapEntry e, Trial t) {
        List<String> changed = new ArrayList<>();
        for (Past p : run.history) {
            String docType = p.doc().docType();
            List<Mapped> vals = p.ev().mapped(t.c.entry(), docType);
            if (vals.stream().anyMatch(m -> m.error() != null)) { t.failures++; continue; }
            Set<String> paths = new LinkedHashSet<>();
            for (Mapped m : p.ev().mapped(e, docType)) paths.add(m.path());
            Map<String, String> wrote = new LinkedHashMap<>();
            // An empty source field writes nothing, so a sent invoice without the element is left as it is.
            for (Mapped m : vals) { paths.add(m.path()); wrote.put(m.path(), m.value() == null || m.value().isBlank() ? null : m.value()); }
            if (paths.isEmpty()) continue;
            t.covered++;
            boolean differs = false, present = false;
            for (String path : paths) {
                String now = p.doc().get(path);
                if (now != null) present = true;
                if (!same(path, now, wrote.get(path))) differs = true;
            }
            if (differs) changed.add(p.id());
            else if (present) t.witnesses++;
        }
        t.historyChanged = changed.size();
        t.changedHistory = changed;
    }

    /** True when the candidate's values clear every finding traced to the entry and bring no new finding. */
    private boolean fixes(Run run, MapEntry e, Rejected r, List<Mapped> values) {
        InvoiceDoc d = write(r.doc(), values, run.order);
        if (d == null) return false;
        List<Hit> after = hits(validator.validate(run.pack, run.version, d), d, r.mapped());
        if (after.stream().anyMatch(h -> h.entries().contains(e.path()))) return false;
        return r.keys().containsAll(keys(after));
    }

    private int[] passAndIntroduced(Run run, MapEntry e, List<Rejected> group, Trial t) {
        int[] out = new int[2];
        IntStream.range(0, group.size()).parallel().forEach(i -> {
            InvoiceDoc d = write(group.get(i).doc(), t.values.get(i), run.order);
            if (d == null) return;
            Report rep = validator.validate(run.pack, run.version, d);
            boolean introduced = !group.get(i).keys().containsAll(keys(hits(rep, d, group.get(i).mapped())));
            synchronized (out) {
                if (rep.passes()) out[0]++;
                if (introduced) out[1]++;
            }
        });
        return out;
    }

    /** A copy of the invoice with the values written in (added where missing, removed where the source has none). Null when that is impossible. */
    static InvoiceDoc write(InvoiceDoc doc, List<Mapped> values, InvoiceDoc.ChildOrder order) {
        InvoiceDoc d = doc.copy();
        try {
            for (Mapped m : values) {
                if (m.value() == null || m.value().isBlank()) {   // an empty source writes nothing: the element is left out
                    if (d.exists(m.path())) d.removeWithEmptyParents(m.path());
                } else if (d.exists(m.path())) {
                    d.set(m.path(), m.value());
                } else {
                    d.add(m.path(), m.value(), order);
                }
            }
            return d;
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    /** Values are equal when their trimmed text is equal; amounts, quantities and percentages when they are the same number. */
    static boolean same(String path, String a, String b) {
        if (a == null || b == null) return a == null && b == null;
        String x = a.strip(), y = b.strip();
        if (x.equals(y)) return true;
        if (!NUMERIC.matcher(Addresses.localName(path)).find()) return false;
        try {
            return new BigDecimal(x).compareTo(new BigDecimal(y)) == 0;
        } catch (NumberFormatException ex) {
            return false;
        }
    }

    // ---- output ----

    private static List<Integer> spread(int size, int max) {
        if (size <= max) return IntStream.range(0, size).boxed().toList();
        return IntStream.range(0, max).mapToObj(i -> (int) ((long) i * size / max)).distinct().toList();
    }

    private static List<String> ordered(List<Rejected> group, Set<String> ids) {
        return group.stream().map(Rejected::id).filter(ids::contains).toList();
    }

    private static String describe(MapEntry e) {
        return "from " + e.from() + " via " + Candidates.via(e);
    }

    /** Each option with a few invoices on which the options disagree, and what it would write there. */
    private static List<Option> options(List<Trial> trials, List<Rejected> group) {
        Map<String, Integer> index = new LinkedHashMap<>();
        for (int i = 0; i < group.size(); i++) index.put(group.get(i).id(), i);
        List<Integer> shown = new ArrayList<>();
        for (int i = 0; i < group.size() && shown.size() < 5; i++) {
            Set<String> written = new HashSet<>();
            for (Trial t : trials) {
                if (t.values == null) continue;
                written.add(t.values.get(i).stream().map(m -> String.valueOf(m.value())).collect(Collectors.joining(" | ")));
            }
            if (written.size() > 1 || trials.size() == 1) shown.add(i);
        }
        List<Option> out = new ArrayList<>();
        for (Trial t : trials) {
            Map<String, String> writes = new LinkedHashMap<>();
            if (t.values != null) {
                for (int i : shown) writes.put(group.get(i).id(), t.values.get(i).stream().map(m -> String.valueOf(m.value())).collect(Collectors.joining(" | ")));
            }
            String note = "fixes " + Math.max(t.fixed, 0) + " of " + group.size() + " rejected invoices; changes " + t.historyChanged
                    + " of " + t.covered + " history invoices; reproduces " + t.witnesses + "; transform fails on " + t.failures + " records";
            out.add(new Option(t.c.entry().from(), t.c.entry().via(), null, writes, note));
        }
        return out;
    }

    private static GroupExplain explain(Cause cause, int cases, List<Rejected> members, MapEntry e, int tried, Map<String, Integer> eliminated,
                                        List<Trial> trials, String decision, List<String> notes, List<String> suspects) {
        Map<String, Integer> fingerprint = new TreeMap<>();
        for (Rejected r : members) for (String k : r.keys()) fingerprint.merge(k, 1, Integer::sum);
        List<BatchAnswer.Trial> shown = trials.stream().limit(12).map(Trial::report).toList();
        List<String> allNotes = new ArrayList<>(notes);
        if (trials.size() > shown.size()) allNotes.add((trials.size() - shown.size()) + " more replayed candidates are not listed.");
        if (!suspects.isEmpty()) allNotes.add("History invoices to check: " + String.join(", ", suspects.subList(0, Math.min(50, suspects.size())))
                + (suspects.size() > 50 ? " and " + (suspects.size() - 50) + " more" : "") + ".");
        return new GroupExplain(cause, cases, fingerprint, e, tried, eliminated, shown, decision, allNotes, suspects, 0);
    }

    private BatchAnswer assemble(Batch batch, List<Rejected> rejected, List<Proposal> proposals, long start) {
        List<Proposal> sorted = new ArrayList<>(proposals);
        sorted.sort(Comparator.comparingInt(Proposal::priority).thenComparingInt(p -> -p.caseIds().size()).thenComparingInt(Proposal::order));
        Set<String> assigned = new HashSet<>();
        Map<Cause, List<String>> groups = new LinkedHashMap<>();
        List<MapEntry> patches = new ArrayList<>();
        List<RecordPatch> recordPatches = new ArrayList<>();
        List<Question> questions = new ArrayList<>();
        List<GroupExplain> explain = new ArrayList<>();
        for (Proposal p : sorted) {
            List<String> members = p.caseIds().stream().filter(id -> !assigned.contains(id)).toList();
            if (members.isEmpty()) continue;
            assigned.addAll(members);
            groups.computeIfAbsent(p.cause(), k -> new ArrayList<>()).addAll(members);
            if (p.patch() != null) patches.add(p.patch());
            if (p.recordPatch() != null) recordPatches.add(p.recordPatch());
            if (p.question() != null) questions.add(p.question());
            GroupExplain x = p.explain();
            explain.add(new GroupExplain(x.cause(), members.size(), x.fingerprint(), x.suspectedEntry(), x.candidatesTried(),
                    x.eliminatedBeforeReplay(), x.replayed(), x.decision(), x.notes(), x.suspectHistory(), x.adopted()));
        }
        // Whatever no entry explains: one group per fingerprint, so unrelated rejections stay apart.
        Map<String, List<Rejected>> unknown = new LinkedHashMap<>();
        for (Rejected r : rejected) {
            if (!assigned.contains(r.id())) unknown.computeIfAbsent(String.join(" ", new TreeMap<>(r.keys().stream()
                    .collect(Collectors.toMap(k -> k, k -> k, (a, b) -> a))).keySet()), k -> new ArrayList<>()).add(r);
        }
        for (Map.Entry<String, List<Rejected>> u : unknown.entrySet()) {
            Cause c = new Cause("unknown", u.getKey().isEmpty() ? "rejected, but the official rules report no fatal finding now"
                    : "fatal findings " + u.getKey() + " are not traced to any field-map entry");
            List<String> ids = u.getValue().stream().map(Rejected::id).toList();
            groups.computeIfAbsent(c, k -> new ArrayList<>()).addAll(ids);
            explain.add(explain(c, ids.size(), u.getValue(), null, 0, Map.of(), List.of(),
                    "No field-map entry writes the values these findings point at, so the engine has no candidate to try.", List.of(), List.of()));
        }
        List<BatchAnswer.Group> out = new ArrayList<>();
        groups.forEach((c, ids) -> out.add(new BatchAnswer.Group(c, ids)));
        double seconds = (System.nanoTime() - start) / 1e9;
        return new BatchAnswer(batch.batchId(), out, patches, recordPatches, new BatchAnswer.Usage(0, 0, 0, 0.0, seconds), questions, explain);
    }
}
