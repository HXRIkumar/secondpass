package dev.secondpass.experiments;

import dev.secondpass.cli.Main;
import dev.secondpass.doc.InvoiceDoc;
import dev.secondpass.rules.Report;
import dev.secondpass.rules.RulePack;
import dev.secondpass.rules.Validator;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * Evidence A. Take each official example that passes. Replace one value at a time with a
 * different value that another official example uses in the same field. Ask the official rules
 * whether the invoice still passes. A swap that passes is a wrong value the validator cannot see.
 *
 * Every (document, field, donor value) combination is tried once, so the result has no randomness.
 */
public final class SwapExperiment {

    record Swap(String file, String path, String from, String to, boolean accepted, Set<String> rules) {}

    public static void run(Validator validator, String packId, String version, Path out) throws IOException {
        RulePack pack = validator.pack(packId, version);
        Map<String, InvoiceDoc> docs = new TreeMap<>();
        Map<String, Report> baseline = new TreeMap<>();
        for (String dir : pack.examples().values()) {
            try (Stream<Path> files = Files.list(validator.root(pack).resolve(dir))) {
                for (Path f : files.filter(p -> p.toString().endsWith(".xml")).sorted().toList()) {
                    byte[] xml = Files.readAllBytes(f);
                    Report r = validator.validate(packId, version, xml);
                    baseline.put(f.getFileName().toString(), r);
                    if (r.passes()) docs.put(f.getFileName().toString(), InvoiceDoc.parse(xml));
                }
            }
        }

        // Every value each field takes anywhere in the passing examples, per document type.
        Map<String, Set<String>> donors = new TreeMap<>();
        docs.forEach((name, doc) -> doc.leaves().forEach((path, value) ->
                donors.computeIfAbsent(doc.docType() + "|" + InvoiceDoc.generic(path).replaceFirst("^/[^/]+", ""),
                        k -> new LinkedHashSet<>()).add(value)));

        List<Swap> swaps = new ArrayList<>();
        docs.forEach((name, doc) -> doc.leaves().forEach((path, value) -> {
            String key = doc.docType() + "|" + InvoiceDoc.generic(path).replaceFirst("^/[^/]+", "");
            for (String donor : donors.get(key)) {
                if (donor.equals(value)) continue;
                InvoiceDoc changed = doc.copy();
                changed.set(path, donor);
                Report r = validator.validate(packId, version, changed.toXml());
                swaps.add(new Swap(name, path, value, donor, r.passes(), r.fatalRuleIds()));
            }
        }));

        Map<String, int[]> byClass = new TreeMap<>();
        Map<String, int[]> byField = new TreeMap<>();
        for (Swap s : swaps) {
            String field = InvoiceDoc.generic(s.path()).replaceFirst("^/[^/]+", "");
            tally(byClass, FieldClass.of(field), s.accepted());
            tally(byField, field, s.accepted());
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("experiment", "one-value swap between official examples");
        result.put("pack", pack.key());
        result.put("examples_total", baseline.size());
        result.put("examples_passing_before_any_change", docs.size());
        result.put("examples_failing_before_any_change", baseline.entrySet().stream()
                .filter(e -> !e.getValue().passes())
                .collect(TreeMap::new, (m, e) -> m.put(e.getKey(), e.getValue().fatalRuleIds()), Map::putAll));
        result.put("swaps", swaps.size());
        result.put("accepted", swaps.stream().filter(Swap::accepted).count());
        result.put("by_class", rows(byClass));
        result.put("by_field", rows(byField));
        result.put("class_definitions", FieldClass.DEFINITIONS);
        Files.createDirectories(out.toAbsolutePath().getParent());
        Main.JSON.writeValue(out.toFile(), result);
        Main.JSON.writeValue(out.resolveSibling(out.getFileName().toString().replace(".json", ".swaps.json")).toFile(), swaps);
        System.out.printf("%s: %d swaps, %d accepted (%.1f%%)%n", pack.key(), swaps.size(),
                swaps.stream().filter(Swap::accepted).count(),
                100.0 * swaps.stream().filter(Swap::accepted).count() / Math.max(1, swaps.size()));
        rows(byClass).forEach((k, v) -> System.out.println("  " + k + " " + v));
    }

    private static void tally(Map<String, int[]> m, String key, boolean accepted) {
        int[] c = m.computeIfAbsent(key, k -> new int[2]);
        c[0]++;
        if (accepted) c[1]++;
    }

    private static Map<String, Map<String, Object>> rows(Map<String, int[]> m) {
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        m.forEach((k, c) -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("swaps", c[0]);
            row.put("accepted", c[1]);
            out.put(k, row);
        });
        return out;
    }
}
