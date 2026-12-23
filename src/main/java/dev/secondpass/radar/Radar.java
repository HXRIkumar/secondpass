package dev.secondpass.radar;

import dev.secondpass.doc.Edit;
import dev.secondpass.doc.InvoiceDoc;
import dev.secondpass.rules.Report;
import dev.secondpass.rules.RulePack;
import dev.secondpass.rules.UblSchema;
import dev.secondpass.rules.Validator;
import net.sf.saxon.s9api.XdmNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

/**
 * Compares two versions of one rule pack in two ways and joins the answers:
 * what changed in the source of each rule, and where the two versions actually give a different
 * verdict on a document. It also checks each changed rule against the publisher's release notes.
 */
public final class Radar {

    /** The smallest change to an official example on which the two versions disagree about one rule. */
    public record Witness(String example, List<String> edits, Set<String> fatalBefore, Set<String> fatalAfter) {
        int rank(String rule) {
            Set<String> diff = new TreeSet<>(fatalBefore);
            diff.addAll(fatalAfter);
            Set<String> both = new TreeSet<>(fatalBefore);
            both.retainAll(fatalAfter);
            diff.removeAll(both);
            int clean = (fatalBefore.isEmpty() || fatalAfter.isEmpty()) ? 0 : 1;   // one side fully accepts
            int only = diff.equals(Set.of(rule)) ? 0 : 1;                        // nothing else differs
            return edits.size() * 100 + clean * 10 + only;
        }
    }

    public static final class RuleBehaviour {
        public int stricter;   // fatal only under the newer version
        public int looser;     // fatal only under the older version
        public Witness stricterWitness;
        public Witness looserWitness;
        public final Set<String> foundBy = new TreeSet<>();
    }

    private static final String ENGINE = "SP-ENGINE";

    public record Options(int pairsPerExample, long seed) {}

    public static Map<String, Object> run(Validator validator, String packId, String before, String after, Options options) throws Exception {
        RulePack oldPack = validator.pack(packId, before), newPack = validator.pack(packId, after);

        // 1. What changed on paper.
        Map<String, List<RuleDiff.Change>> changes = new TreeMap<>();
        Map<String, Integer> ruleCounts = new TreeMap<>();
        for (String docType : newPack.sources().keySet()) {
            Map<String, RuleDef> a = RuleIndex.load(docType, paths(validator, oldPack, oldPack.sources().getOrDefault(docType, List.of())));
            Map<String, RuleDef> b = RuleIndex.load(docType, paths(validator, newPack, newPack.sources().get(docType)));
            ruleCounts.put(docType + " " + before, a.size());
            ruleCounts.put(docType + " " + after, b.size());
            for (RuleDiff.Change c : RuleDiff.diff(a, b)) changes.computeIfAbsent(c.id(), k -> new ArrayList<>()).add(c);
        }
        // A pack can be built from several rule files (a common layer and a local one); count each.
        Map<String, Integer> sourceCounts = new TreeMap<>();
        Map<String, Set<String>> sourceOf = new TreeMap<>();
        for (RulePack p : List.of(oldPack, newPack)) {
            for (String file : new TreeSet<>(p.sources().values().stream().flatMap(List::stream).toList())) {
                Set<String> found = RuleIndex.load("", paths(validator, p, List.of(file))).keySet();
                sourceCounts.put(p.version() + " " + file, found.size());
                for (String id : found) sourceOf.computeIfAbsent(id, k -> new TreeSet<>()).add(Path.of(file).getFileName().toString());
            }
        }
        String notes = releaseNotes(validator, newPack);
        List<Mutator.Hint> hints = new ArrayList<>();
        changes.values().forEach(list -> list.forEach(c -> {
            if (c.kind() != RuleDiff.Kind.MESSAGE) hints.add(Mutator.Hint.of((c.oldLogic() == null ? "" : c.oldLogic()) + " " + (c.newLogic() == null ? "" : c.newLogic())));
        }));

        // 2. Where the verdict really differs: official examples of both versions, then small changes to them.
        Map<String, InvoiceDoc> examples = new TreeMap<>();
        Set<String> seen = new LinkedHashSet<>();
        for (RulePack p : List.of(oldPack, newPack)) {
            for (String dir : p.examples().values()) {
                try (Stream<Path> files = Files.list(validator.root(p).resolve(dir))) {
                    for (Path f : files.filter(x -> x.toString().endsWith(".xml")).sorted().toList()) {
                        byte[] xml = Files.readAllBytes(f);
                        if (seen.add(sha(xml))) examples.put(p.version() + "/" + f.getFileName(), InvoiceDoc.parse(xml));
                    }
                }
            }
        }
        Map<String, Set<String>> donors = new TreeMap<>();
        examples.values().forEach(doc -> doc.leaves().forEach((path, value) ->
                donors.computeIfAbsent(Mutator.donorKey(doc, path), k -> new LinkedHashSet<>()).add(value)));

        Map<String, RuleBehaviour> behaviour = new ConcurrentHashMap<>();
        Map<String, int[]> arms = new ConcurrentHashMap<>();        // arm -> [well-shaped variants, pass->fail, fail->pass, any rule differs, not well-shaped]
        UblSchema schema = validator.schema(newPack);
        Map<String, Object> exampleTable = new TreeMap<>();
        long started = System.nanoTime();

        examples.entrySet().parallelStream().forEach(entry -> {
            String name = entry.getKey();
            InvoiceDoc base = entry.getValue();
            Set<String>[] verdict = verdicts(validator, packId, before, after, base);
            record(behaviour, arms, "example", name, List.of(), verdict);
            Ctx ctx = new Ctx(validator, schema, packId, before, after, behaviour, arms);
            synchronized (exampleTable) {
                exampleTable.put(name, Map.of("fatal_" + before, verdict[0], "fatal_" + after, verdict[1]));
            }
            List<Mutator.Variant> singles = Mutator.singles(base, donors, hints);
            for (Mutator.Variant v : singles) tryVariant(ctx, base, name, v.arm(), v.edits());
            Random random = new Random(options.seed() ^ name.hashCode());
            for (int i = 0; i < options.pairsPerExample() && singles.size() > 1; i++) {
                List<Edit> pair = new ArrayList<>(singles.get(random.nextInt(singles.size())).edits());
                pair.addAll(singles.get(random.nextInt(singles.size())).edits());
                tryVariant(ctx, base, name, "pair", pair);
            }
            List<List<Edit>> pools = Mutator.guidedPools(base, hints);
            for (int i = 0; i < options.pairsPerExample() && !pools.isEmpty(); i++) {
                List<Edit> pool = pools.get(random.nextInt(pools.size()));
                tryVariant(ctx, base, name, "guided_pair", List.of(pool.get(random.nextInt(pool.size())), pool.get(random.nextInt(pool.size()))));
            }
        });
        double seconds = (System.nanoTime() - started) / 1e9;

        // 3. Join.
        List<Map<String, Object>> rules = new ArrayList<>();
        Set<String> ids = new TreeSet<>(changes.keySet());
        ids.addAll(behaviour.keySet());
        for (String id : ids) {
            Map<String, Object> row = new LinkedHashMap<>();
            List<RuleDiff.Change> cs = changes.getOrDefault(id, List.of());
            RuleBehaviour b = behaviour.get(id);
            row.put("id", id);
            row.put("source_change", cs.isEmpty() ? "NONE" : strongest(cs).name());
            row.put("doc_types", cs.stream().map(RuleDiff.Change::docType).toList());
            row.put("sources", sourceOf.getOrDefault(id, Set.of()));
            if (!cs.isEmpty()) {
                RuleDiff.Change c = cs.get(0);
                row.put("flag_before", c.oldFlag());
                row.put("flag_after", c.newFlag());
                if (oldPack.ruleTextMayBeCopied() && newPack.ruleTextMayBeCopied()) {
                    row.put("message", c.newText() != null ? c.newText() : c.oldText());
                    row.put("logic_before", c.oldLogic());
                    row.put("logic_after", c.newLogic());
                }
            }
            row.put("in_release_notes", notes == null ? null : mentioned(notes, id));
            row.put("behaviour", b == null ? "no difference found" : b.stricter > 0 && b.looser > 0 ? "both" : b.stricter > 0 ? "stricter" : "looser");
            if (b != null) {
                row.put("variants_stricter", b.stricter);
                row.put("variants_looser", b.looser);
                row.put("found_by", b.foundBy);
                row.put("witness_stricter", b.stricterWitness);
                row.put("witness_looser", b.looserWitness);
            }
            rules.add(row);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("pack", packId);
        out.put("before", before);
        out.put("after", after);
        out.put("rule_counts", ruleCounts);
        out.put("rule_counts_by_source", sourceCounts);
        out.put("release_notes_checked", notes != null);
        out.put("examples", examples.size());
        out.put("seconds", Math.round(seconds * 10) / 10.0);
        out.put("pairs_per_example", options.pairsPerExample());
        out.put("seed", options.seed());
        Map<String, Object> armTable = new TreeMap<>();
        arms.forEach((arm, c) -> armTable.put(arm, new TreeMap<>(Map.of("well_shaped_variants", c[0], "pass_to_fail", c[1],
                "fail_to_pass", c[2], "any_rule_differs", c[3], "not_well_shaped_skipped", c[4]))));
        out.put("arms", armTable);
        out.put("summary", summary(rules));
        out.put("rules", rules);
        out.put("example_verdicts", exampleTable);
        return out;
    }

    private static Map<String, Object> summary(List<Map<String, Object>> rules) {
        Map<String, Object> s = new LinkedHashMap<>();
        for (String kind : List.of("ADDED", "REMOVED", "LOGIC", "SEVERITY", "MESSAGE", "NONE")) {
            List<Map<String, Object>> of = rules.stream().filter(r -> kind.equals(r.get("source_change"))).toList();
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("rules", of.size());
            row.put("not_in_release_notes_by_id", of.stream().filter(r -> Boolean.FALSE.equals(r.get("in_release_notes"))).map(r -> r.get("id")).toList());
            row.put("behaviour_difference_found", of.stream().filter(r -> !"no difference found".equals(r.get("behaviour"))).count());
            row.put("found_only_with_guidance", of.stream().filter(r -> r.get("found_by") instanceof Set<?> f && !f.isEmpty()
                    && !f.contains("blind") && !f.contains("example") && !f.contains("pair")).map(r -> r.get("id")).toList());
            s.put(kind, row);
        }
        return s;
    }

    private static RuleDiff.Kind strongest(List<RuleDiff.Change> cs) {
        return cs.stream().map(RuleDiff.Change::kind).min(Enum::compareTo).orElseThrow();
    }

    private record Ctx(Validator validator, UblSchema schema, String packId, String before, String after,
                       Map<String, RuleBehaviour> behaviour, Map<String, int[]> arms) {}

    private static void tryVariant(Ctx c, InvoiceDoc base, String name, String arm, List<Edit> edits) {
        InvoiceDoc changed = base.copy();
        try {
            for (Edit e : edits) e.applyTo(changed, c.schema());
        } catch (IllegalArgumentException e) {
            return;   // the second change of a pair no longer applies after the first
        }
        // A document that is not shaped like an invoice never reaches the business rules in practice.
        if (c.schema() != null && !c.schema().check(changed).isEmpty()) {
            int[] counts = c.arms().computeIfAbsent(arm, k -> new int[5]);
            synchronized (counts) { counts[4]++; }
            return;
        }
        record(c.behaviour(), c.arms(), arm, name, edits, verdicts(c.validator(), c.packId(), c.before(), c.after(), changed));
    }

    @SuppressWarnings("unchecked")
    private static Set<String>[] verdicts(Validator validator, String packId, String before, String after, InvoiceDoc doc) {
        try {
            XdmNode node = validator.parse(doc.toXml());
            Report a = validator.validate(packId, before, node), b = validator.validate(packId, after, node);
            return new Set[]{a.fatalRuleIds(), b.fatalRuleIds()};
        } catch (Exception e) {
            return new Set[]{Set.of("SP-XML"), Set.of("SP-XML")};
        }
    }

    private static void record(Map<String, RuleBehaviour> behaviour, Map<String, int[]> arms, String arm, String example,
                               List<Edit> edits, Set<String>[] v) {
        int[] c = arms.computeIfAbsent(arm, k -> new int[5]);
        boolean differs = !v[0].equals(v[1]);
        synchronized (c) {
            c[0]++;
            if (v[0].isEmpty() && !v[1].isEmpty()) c[1]++;
            if (!v[0].isEmpty() && v[1].isEmpty()) c[2]++;
            if (differs) c[3]++;
        }
        if (!differs) return;
        Witness w = new Witness(example, edits.stream().map(Edit::toString).toList(), v[0], v[1]);
        // When the official rules stop with an error under one version, that version reports only part
        // of its findings. The stop itself is the difference; the other rules cannot be compared.
        boolean stopped = v[0].contains(ENGINE) || v[1].contains(ENGINE);
        for (String rule : v[1]) if (!v[0].contains(rule) && (!stopped || rule.equals(ENGINE))) note(behaviour, rule, arm, w, true);
        for (String rule : v[0]) if (!v[1].contains(rule) && (!stopped || rule.equals(ENGINE))) note(behaviour, rule, arm, w, false);
    }

    private static void note(Map<String, RuleBehaviour> behaviour, String rule, String arm, Witness w, boolean stricter) {
        RuleBehaviour b = behaviour.computeIfAbsent(rule, k -> new RuleBehaviour());
        synchronized (b) {
            b.foundBy.add(arm);
            if (stricter) {
                b.stricter++;
                if (b.stricterWitness == null || better(w, b.stricterWitness, rule)) b.stricterWitness = w;
            } else {
                b.looser++;
                if (b.looserWitness == null || better(w, b.looserWitness, rule)) b.looserWitness = w;
            }
        }
    }

    /** Smaller is better; ties go to a fixed order so that two runs give the same witness. */
    private static boolean better(Witness a, Witness b, String rule) {
        int ra = a.rank(rule), rb = b.rank(rule);
        if (ra != rb) return ra < rb;
        return (a.example() + a.edits()).compareTo(b.example() + b.edits()) < 0;
    }

    /** True when the rule id appears in the release notes of the newer version. */
    static boolean mentioned(String notes, String id) {
        return java.util.regex.Pattern.compile("(?<![A-Za-z0-9-])" + java.util.regex.Pattern.quote(id.toLowerCase()) + "(?![A-Za-z0-9]|-[a-z0-9])")
                .matcher(notes).find();
    }

    private static String releaseNotes(Validator validator, RulePack pack) throws IOException {
        if (pack.releaseNotes() == null) return null;
        Path file = validator.root(pack).resolve(pack.releaseNotes().text()).normalize();
        if (!Files.exists(file)) return null;
        List<String> lines = Files.readAllLines(file);
        StringBuilder b = new StringBuilder();
        boolean in = pack.releaseNotes().sectionStart() == null;
        for (String line : lines) {
            String t = line.strip();
            if (t.equals(pack.releaseNotes().sectionStart())) in = true;
            else if (in && t.equals(pack.releaseNotes().sectionEnd())) break;
            if (in) b.append(line).append('\n');
        }
        // Rule ids are often broken across lines after a hyphen; join them again.
        String text = b.toString().toLowerCase();
        return text + "\n" + text.replaceAll("-\\s*\\n\\s*", "-");
    }

    private static List<Path> paths(Validator validator, RulePack pack, List<String> relative) {
        return relative.stream().map(r -> validator.root(pack).resolve(r)).toList();
    }

    private static String sha(byte[] b) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b));
    }

    private Radar() {}
}
